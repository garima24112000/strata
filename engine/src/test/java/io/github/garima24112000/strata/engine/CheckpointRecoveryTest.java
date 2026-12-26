package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.storage.ListedTable;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.TableEntry;
import io.github.garima24112000.strata.storage.TableFiles;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** What a start makes of manifest, tables and log (ADR-011, section 4 and section 7). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CheckpointRecoveryTest {
    private static final LogLimits LIMITS = LogLimits.of(LogLevel.ALWAYS, Long.MAX_VALUE);
    private static final String MANIFEST = "MANIFEST";

    /** The disk of a server with 3 tables, 7 records and several log files, after it has stopped. */
    private Map<String, byte[]> files;
    private Map<String, String> content;

    @BeforeEach
    void aServerWithTables() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE));
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1".repeat(600)), Cmd.set("b", "2".repeat(600)));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.set("a", "3".repeat(600)), Cmd.set("c", "4".repeat(600)));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.rpush("l", "x", "y"), Cmd.set("d", "6"));
            MemtableKit.freeze(h);
            FlushKit.run(h, Cmd.del("d"));
            FlushKit.awaitInstalled(log);
        }
        assertEquals(6, FlushKit.checkpoint(log));
        assertEquals(3, FlushKit.listed(log).size());
        files = files(log.disk);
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
        return new DiskState("made by a test", new TreeMap<>(files), List.of(), false).disk();
    }

    private static LogOnTestDisk start(Map<String, byte[]> files, UnaryOperator<io.github.garima24112000.strata.storage.Directory> between)
            throws Exception {
        return new LogOnTestDisk(disk(files), LogOnTestDisk.SMALL, LIMITS, FlushKit.EACH, between);
    }

    private List<String> logs() {
        return files.keySet().stream().filter(name -> name.startsWith("wal-")).toList();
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

    @Test
    void noLogFileIsDeleted() throws Exception {
        LogOnTestDisk found = start(files, UnaryOperator.identity());
        assertEquals(logs(), found.disk.list().stream().filter(name -> name.startsWith("wal-")).toList());
        assertEquals(logs().size(), found.info().logSegments());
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
}
