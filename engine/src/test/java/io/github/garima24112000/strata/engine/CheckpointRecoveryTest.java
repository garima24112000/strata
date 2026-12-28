package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.ListedTable;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.TableEntry;
import io.github.garima24112000.strata.storage.TableFiles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;

/** What a start makes of manifest, tables and log (ADR-011, section 4 and section 7). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CheckpointRecoveryTest {
    /** Tag of a test that does not use {@link #files}. */
    private static final String OWN_SERVER = "own-server";

    private static final LogLimits LIMITS = LogLimits.of(LogLevel.ALWAYS, Long.MAX_VALUE);
    private static final String MANIFEST = "MANIFEST";

    /** The disk of a server with 3 tables and 7 records that died before it deleted the first log file: all of them are there. */
    private Map<String, byte[]> files;
    private Map<String, String> content;

    @BeforeEach
    void aServerWithTables(TestInfo test) throws Exception {
        if (test.getTags().contains(OWN_SERVER)) {
            return; // so that a wrong start fails in the test itself
        }
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE));
        log.gate.hold(Kind.FORCE, TableFiles.name(1)); // so that all three are installed at once
        log.gate.hold(Kind.DELETE, "wal-");
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1".repeat(600)), Cmd.set("b", "2".repeat(600)));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.set("a", "3".repeat(600)), Cmd.set("c", "4".repeat(600)));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.rpush("l", "x", "y"), Cmd.set("d", "6"));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.del("d"));
            log.flusher().await(f -> f.written() == 2);
            log.gate.release(Kind.FORCE);
            log.flusher().await(f -> f.waiting() == 0); // installed
            log.gate.awaitHeld();
            assertEquals(6, FlushKit.checkpoint(log));
            assertEquals(3, FlushKit.listed(log).size());
            files = log.gate.between(() -> files(log.disk));
            log.gate.release();
        }
        assertTrue(logs().size() >= 3, () -> "log files: " + logs());
        content = FlushKit.content(start(files, UnaryOperator.identity()));
        assertEquals(4, content.size());
    }

    private static Map<String, byte[]> files(PowerLossDisk disk) {
        Map<String, byte[]> files = new TreeMap<>();
        disk.list().forEach(name -> files.put(name, disk.bytes(name)));
        return files;
    }

    private static PowerLossDisk disk(Map<String, byte[]> files) {
        return new DiskState("made by a test", new TreeMap<>(files), List.of(), false, null, false).disk();
    }

    private static LogOnTestDisk start(Map<String, byte[]> files, UnaryOperator<io.github.garima24112000.strata.storage.Directory> between)
            throws Exception {
        return new LogOnTestDisk(disk(files), LogOnTestDisk.SMALL, LIMITS, FlushKit.EACH, between);
    }

    private List<String> logs() {
        return logs(files.keySet());
    }

    private static List<String> logs(Collection<String> names) {
        return names.stream().filter(name -> name.startsWith("wal-")).toList();
    }

    private List<String> tables() {
        return files.keySet().stream().filter(name -> name.startsWith("table-")).toList();
    }

    private byte[] aLog() {
        return files.get(logs().getFirst());
    }

    private static byte[] changed(byte[] bytes, int at) {
        byte[] other = bytes.clone();
        other[at] ^= 1;
        return other;
    }

    /** The start names a reason with {@code reason}, and has changed nothing. */
    private void assertRefused(String reason) throws Exception {
        PowerLossDisk disk = disk(files);
        StartRefusedException e = assertThrows(StartRefusedException.class,
                () -> new LogOnTestDisk(disk, LogOnTestDisk.SMALL, LIMITS, FlushKit.EACH, UnaryOperator.identity()));
        assertTrue(e.getMessage().contains(reason), e::getMessage);
        Map<String, byte[]> after = files(disk);
        assertEquals(files.keySet(), after.keySet());
        files.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), name));
    }

    /** Planted M13. A whole table of this log, and a file that is no table at all; the first would add a key and change one. */
    @Test
    void aTableThatIsNotListedIsRemovedUnread() throws Exception {
        PowerLossDisk disk = disk(files);
        byte[] none = Cmd.bytes("not a table");
        ListedTable whole = TableFiles.write(disk, aLog(), 50, 7, 8, Harness.START, List.of(
                new TableEntry.StringValue(7, Cmd.bytes("a"), Expiry.NONE, Cmd.bytes("ghost")),
                new TableEntry.StringValue(8, Cmd.bytes("ghost"), Expiry.NONE, Cmd.bytes("ghost"))));
        files = files(disk);
        files.put(TableFiles.name(60), none);
        List<RecordingDisk> recorded = new ArrayList<>();
        LogOnTestDisk found = start(files, gate -> {
            recorded.add(new RecordingDisk(gate));
            return recorded.getFirst();
        });
        assertEquals(content, FlushKit.content(found));
        assertEquals(3, TableFiles.tables(found.disk).size());
        assertFalse(recorded.getFirst().opened().contains(TableFiles.name(whole)), "it was opened");
        assertFalse(recorded.getFirst().opened().contains(TableFiles.name(60)), "it was opened");
        assertEquals(61, FlushKit.manifest(found).nextTable(), "no number is used twice");
        assertEquals(content, FlushKit.content(found.restart(true)), "the removal and the numbers are safe");
    }

    /** Without a manifest too: the first flush was interrupted. */
    @Test
    void aTableBeforeTheFirstManifestIsRemovedUnread() throws Exception {
        files.remove(MANIFEST);
        LogOnTestDisk found = start(files, UnaryOperator.identity());
        assertEquals(0, found.log.checkpoint());
        assertEquals(content, FlushKit.content(found), "from the log alone");
        assertEquals(List.of(), TableFiles.tables(found.disk));
    }

    @Test
    void aTemporaryManifestIsRemoved() throws Exception {
        files.put("MANIFEST.tmp", Cmd.bytes("half"));
        LogOnTestDisk found = start(files, UnaryOperator.identity());
        assertEquals(content, FlushKit.content(found));
        assertFalse(found.disk.list().contains("MANIFEST.tmp"));
    }

    /** Section 7, step 9. */
    @Test
    void leftoverLogFilesAreDeleted() throws Exception {
        LogOnTestDisk found = start(files, UnaryOperator.identity());
        assertEquals(List.of(logs().getLast()), logs(found.disk.list()));
        assertEquals(1, found.info().logSegments());
        assertEquals(found.disk.bytes(logs().getLast()).length, found.info().logBytes());
        assertEquals(content, FlushKit.content(found.restart(true)));
    }

    /** What is wholly at or below K is in the tables. Damage in such a file does not matter, because nobody reads it. */
    @Test
    void aLogFileBehindTheChainIsNotRead() throws Exception {
        files.put(logs().getFirst(), changed(aLog(), 200));
        assertEquals(content, FlushKit.content(start(files, UnaryOperator.identity())));
    }

    /** Section 2: everything up to K had been synced, so a bad record there is never the end of an interrupted write. */
    @Test
    void aBadRecordAtOrBelowTheCheckpointIsDamage() throws Exception {
        String last = logs().getLast();
        long first = Long.parseLong(last.substring(4, 23));
        assertTrue(first <= 6, "the last file begins at seq " + first);
        files.put(last, Arrays.copyOf(files.get(last), 100));
        assertRefused("the tables hold everything up to seq 6");
    }

    @Test
    void aLogThatEndsBeforeTheCheckpointIsRefused() throws Exception {
        files.remove(logs().getLast());
        assertRefused("the tables hold everything up to seq 6");
    }

    @Test
    void aManifestOrTablesWithoutALogAreRefused() throws Exception {
        logs().forEach(files::remove);
        assertRefused("no log file that can be used");
        files.remove(MANIFEST);
        assertRefused("no log file that can be used");
    }

    @Test
    void aManifestOfAnotherLogIsRefused() throws Exception {
        LogOnTestDisk other = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
        try (Harness h = FlushKit.start(other, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1"));
            FlushKit.awaitInstalled(other);
        }
        Map<String, byte[]> others = files(other.disk);
        files.put(MANIFEST, others.get(MANIFEST));
        assertRefused("belongs to another log");
    }

    @Test
    void aListedTableThatIsMissingOrDamagedIsRefused() throws Exception {
        String table = tables().get(1);
        byte[] whole = files.get(table);
        files.put(table, changed(whole, whole.length / 2));
        assertRefused(table);
        files.put(table, Arrays.copyOf(whole, whole.length - 1));
        assertRefused(table);
        files.remove(table);
        assertRefused(table);
    }

    /** The checks of the tables together: each table alone is right, but the first one of a list or a hash is not there. */
    @Test
    void aListWithAHoleOrAHashWithoutAFieldIsRefused() throws Exception {
        TableFiles.Listed manifest = TableFiles.manifest(disk(files));
        Map<String, byte[]> before = files;
        byte[] key = Cmd.bytes("z");
        Map<String, List<TableEntry>> wrong = Map.of(
                "are in no table", List.of(new TableEntry.ListHeader(7, key, 7, 0, 2, Expiry.NONE),
                        new TableEntry.ListElement(7, key, 7, 1, Cmd.bytes("second"))),
                "a hash of 2 fields", List.of(new TableEntry.HashHeader(7, key, 7, 2, Expiry.NONE),
                        new TableEntry.HashField(7, key, 7, Cmd.bytes("f"), Cmd.bytes("v"))));
        for (Map.Entry<String, List<TableEntry>> e : wrong.entrySet()) {
            PowerLossDisk disk = disk(before);
            List<ListedTable> tables = new ArrayList<>(manifest.tables());
            tables.add(TableFiles.write(disk, aLog(), 50, 7, 7, Harness.START, e.getValue()));
            TableFiles.replaceManifest(disk, aLog(), new TableFiles.Listed(manifest.edition() + 1, 7, Harness.START, manifest.clockFloor(),
                    51, tables));
            files = files(disk);
            assertRefused(e.getKey());
        }
    }

    /**
     * An empty last file at K + 1 whose creation was interrupted has never held a record. The file before it has the record at K, so the
     * chain begins there.
     */
    @Test
    void anUnfinishedLastFileBehindTheCheckpointIsLeftOut() throws Exception {
        files.put("wal-%019d.log".formatted(8), new byte[0]);
        assertEquals(content, FlushKit.content(start(files, UnaryOperator.identity())));
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1"), Cmd.set("b", "2"));
            FlushKit.awaitInstalled(log);
        }
        for (int size : new int[] {0, 30, 72}) {
            Map<String, byte[]> with = files(log.disk);
            with.put("wal-%019d.log".formatted(3), Arrays.copyOf(aLog(), size)); // 72: a whole header, but of a freed block
            LogOnTestDisk found = start(with, UnaryOperator.identity());
            assertEquals(2, found.log.checkpoint());
            assertEquals(2, found.log.state().lastSeq());
            assertEquals(FlushKit.content(log), FlushKit.content(found));
        }
    }

    /** A server that turns tables on finds a long log. It is frozen once, after the replay, and flushed. */
    @Test
    void aLogWithoutTablesIsFlushedAfterTheStart() throws Exception {
        files.keySet().removeIf(name -> !name.startsWith("wal-"));
        LogOnTestDisk found = start(files, UnaryOperator.identity());
        assertEquals(0, found.log.checkpoint());
        try (Harness h = FlushKit.start(found, Harness.START)) {
            h.sync();
            FlushKit.awaitInstalled(found);
        }
        assertEquals(List.of(7L), FlushKit.listed(found), "one table for the whole log");
        LogOnTestDisk next = found.restart(true);
        assertEquals(7, next.log.checkpoint());
        assertEquals(content, FlushKit.content(next));
        assertEquals(List.of(7L), FlushKit.listed(next));
    }

    /** A server that turns them off again must still read them. */
    @Test
    void tablesAreReadAlsoIfNoneAreWritten() throws Exception {
        LogOnTestDisk found = new LogOnTestDisk(disk(files), LogOnTestDisk.SMALL, LIMITS, UnaryOperator.identity());
        assertEquals(6, found.log.checkpoint());
        assertEquals(content, FlushKit.content(found));
    }

    // ---- crashes while log files are deleted

    /** Everything a server did, and the places in its disk's record at which steps 8 and 9 began and ended. */
    private record Deletion(LogOnTestDisk log, int from, int to) {
    }

    /** Writes, a flush up to {@code k}, more writes, and then the deletion of log files with nothing else at the same time. */
    private static Deletion deletion(long k, Command[] upToK, Command... after) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE));
        log.gate.hold(Kind.DELETE, "wal-");
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, upToK);
            log.gate.hold(Kind.FORCE, "table-");
            MemtableKit.freeze(h);
            FlushKit.run(h, after);
            log.gate.release(Kind.FORCE);
            log.flusher().await(f -> f.waiting() == 0); // installed
            log.gate.awaitHeld();
            assertEquals(k, FlushKit.checkpoint(log));
            int before = log.disk.calls();
            log.gate.release();
            FlushKit.awaitInstalled(log);
            return new Deletion(log, before, log.disk.calls());
        }
    }

    /** Starts on {@code disk}, and returns the seqs of the records that the store was given, in order. */
    private static List<Long> applied(PowerLossDisk disk, long checkpoint, long last, String what) throws Exception {
        List<Long> seqs = new ArrayList<>();
        CommittedStore store = StartState.empty().store();
        CommittedStore counting = (CommittedStore) Proxy.newProxyInstance(CommittedStore.class.getClassLoader(),
                new Class<?>[] {CommittedStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("apply") && ((CommitRecord) args[0]).time() > 0) { // what comes from tables has no time
                        seqs.add(((CommitRecord) args[0]).seq());
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        try {
            DurableLog found = DurableLog.openIn(disk, LogOnTestDisk.SMALL, LIMITS, FlushKit.EACH, LogClock.SYSTEM,
                    new StartState(counting, 0, 0), warning -> { });
            assertEquals(checkpoint, found.checkpoint(), what);
            assertEquals(last, found.state().lastSeq(), what);
            found.stage().close();
        } catch (StartRefusedException | IllegalArgumentException | IllegalStateException e) {
            throw new AssertionError(what + ": the store was given " + seqs + ", then the start ended: " + e, e);
        }
        return seqs;
    }

    /**
     * Planted M2. K is 6, and P is 8. The file that holds K also holds 5 and 7, so it stays and is read; the four files before it are
     * deleted, or some of them are back.
     */
    @Test
    @Tag(OWN_SERVER)
    void noRecordIsAppliedTwiceAfterACrashDuringLogDeletion() throws Exception {
        String big = "v".repeat(600);
        Deletion deletion = deletion(6, new Command[] {Cmd.set("a", big), Cmd.set("b", big), Cmd.set("a", big), Cmd.set("c", big),
            Cmd.set("a", "v".repeat(300)), Cmd.lpush("l", "x")}, Cmd.rpush("l", "z"), Cmd.set("d", big + big));
        int states = 0;
        Set<Integer> logFiles = new TreeSet<>();
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 8L), logs(deletion.log().disk.afterProcessCrashAt(deletion.from(), false).list()).stream()
                .map(name -> Long.parseLong(name.replaceAll("[^0-9]", ""))).toList(), "K and K + 1 are in one file");
        for (int calls = deletion.from(); calls <= deletion.to(); calls++) {
            List<PowerLossDisk> left = new ArrayList<>(List.of(deletion.log().disk.afterProcessCrashAt(calls, false)));
            deletion.log().disk.cutAt(calls).all(state -> left.add(state.disk()));
            for (PowerLossDisk disk : left) {
                List<String> found = logs(disk.list());
                logFiles.add(found.size());
                assertEquals(List.of(7L, 8L), applied(disk, 6, 8, "after call " + calls + " with " + found));
                states++;
            }
        }
        System.out.println("crash during log deletion: " + (deletion.to() - deletion.from() + 1) + " places, " + states + " states");
        assertEquals(Set.of(2, 3, 4, 5, 6), logFiles, "how many log files were left");
    }

    /** Planted M11. Of six log files five are deleted, and each deletion reaches the disk on its own (ADR-005, section 1). */
    @Test
    @Tag(OWN_SERVER)
    void aGapAmongDeletedLogFilesIsNotDamage() throws Exception {
        List<Command> writes = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            writes.add(Cmd.set("k" + i % 3, i + "v".repeat(600)));
        }
        Deletion deletion = deletion(5, writes.toArray(Command[]::new), Cmd.set("last", "v".repeat(600)));
        Map<String, String> all = FlushKit.content(deletion.log());
        assertEquals(4, all.size());
        Set<List<String>> left = new HashSet<>();
        Set<Integer> afterwards = new TreeSet<>();
        deletion.log().disk.cutAt(deletion.from() + 5).all(state -> {
            left.add(logs(state.files().keySet()));
            try {
                LogOnTestDisk found = start(state.files(), UnaryOperator.identity());
                assertEquals(all, FlushKit.content(found), state::what);
                afterwards.add(logs(found.disk.list()).size());
            } catch (StartRefusedException e) {
                throw new AssertionError(logs(state.files().keySet()) + ": " + e.getMessage(), e);
            } catch (Exception e) {
                throw new AssertionError(state.what(), e);
            }
        });
        assertEquals(32, left.size(), "each of the five is there or not");
        assertEquals(Set.of(1), afterwards, "each start deletes what came back");
        assertTrue(left.contains(List.of("wal-%019d.log".formatted(1), "wal-%019d.log".formatted(6))), "only the first and the last");
    }
}
