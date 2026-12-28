package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.LogWriter;
import io.github.garima24112000.strata.storage.StartRefusedException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.HashSet;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A machine with a server's log on a simulated disk, which can lose its power at any call to that disk (ADR-005, section 2). For the
 * server's tests, which see neither {@code storage} nor {@code faults}.
 *
 * <p>The disk's record also holds when the server was ready ({@link Began}), what the log reported ({@link Committed}), and what the test
 * {@link #note}s. One machine is one start of the server; {@link #afterProcessCrash} and {@link LeftOver#restart} give the next one.
 */
public final class PowerLossMachine {
    /**
     * @param maxUnsyncedBytes B, at {@link LogLevel#EVERYSEC}
     * @param memtables when committed writes go into tables; null for never
     */
    public record Settings(LogLevel level, long segmentBytes, long maxUnsyncedBytes, MemtableLimits memtables) {
        /** What the production server has. */
        public static Settings production(LogLevel level) {
            return new Settings(level, LogSettings.DEFAULT.segmentBytes(), LogLimits.of(level, Long.MAX_VALUE).maxUnsyncedBytes(),
                    MemtableLimits.DEFAULT);
        }
    }

    /** Noted when recovery has ended: the server goes on after this seq. */
    public record Began(long lastSeq) {
    }

    /**
     * Noted just before the server hears that everything up to this seq is committed.
     *
     * @param durable D: everything up to this seq is synced
     */
    public record Committed(long seq, long durable) {
    }

    /** Noted just before the server hears that a write or a sync failed at this seq. */
    public record Failed(long seq) {
    }

    /** One key of a recovered store: a string, a list or a hash, the others being null, and its expiry. */
    public record Content(Key key, byte[] string, List<byte[]> list, TreeMap<Key, byte[]> hash, long at) {
    }

    /**
     * @param refused why the server did not start, or null; then the rest is what it found
     * @param checkpoint the writes up to this seq came from tables
     * @param time where the executor's time starts
     * @param tables the tables alone, read before the start; null in {@link #found}
     */
    public record Recovered(String refused, long lastSeq, long checkpoint, long time, List<Content> contents, TablesAlone tables) {
        private static Recovered not(String reason, TablesAlone tables) {
            return new Recovered(reason, 0, 0, 0, null, tables);
        }
    }

    private final PowerLossDisk disk;
    private final Settings settings;
    private final LongSupplier syncNanos;
    private final DurableLog log;
    /** By seq: what the log records up to it take. */
    private final ConcurrentSkipListMap<Long, Long> bytesThrough;
    private final CommitStage stage;
    private final int callsAtStart;
    /** What the log warned about. */
    public final List<String> warnings = new CopyOnWriteArrayList<>();

    /** A new machine with an empty disk. {@code syncNanos} is asked before each sync how long it takes. */
    public PowerLossMachine(Settings settings, LongSupplier syncNanos) throws IOException {
        this(new PowerLossDisk(), settings, syncNanos, new TreeMap<>(Map.of(0L, 0L)));
    }

    private PowerLossMachine(PowerLossDisk disk, Settings settings, LongSupplier syncNanos, Map<Long, Long> bytesThrough) throws IOException {
        this.disk = disk;
        this.settings = settings;
        this.syncNanos = syncNanos;
        disk.syncsTake(syncNanos);
        this.log = open(disk, settings, warnings::add);
        this.bytesThrough = new ConcurrentSkipListMap<>(bytesThrough);
        this.bytesThrough.tailMap(log.state().lastSeq(), false).clear();
        this.stage = new NotingStage();
        disk.note(new Began(log.state().lastSeq()));
        this.callsAtStart = disk.calls();
    }

    private static DurableLog open(PowerLossDisk disk, Settings settings, Consumer<String> warnings) throws IOException {
        return DurableLog.openIn(disk, new LogSettings(settings.segmentBytes(), 1 << 16),
                LogLimits.of(settings.level(), Long.MAX_VALUE).withMaxUnsyncedBytes(settings.maxUnsyncedBytes()), settings.memtables(),
                LogClock.SYSTEM, StartState.empty(), warnings);
    }

    /** The log, for one server. */
    public CommitStage stage() {
        return stage;
    }

    public StartState state() {
        return log.state();
    }

    /** What the start found. Only before the first command, because the store goes on from there. */
    public Recovered found() {
        return new Recovered(null, log.state().lastSeq(), log.checkpoint(), log.state().lastTime(), contents(log.state().store()), null);
    }

    /** K: the writes up to it came from tables. */
    public long checkpoint() {
        return log.checkpoint();
    }

    /**
     * What flushes did since this server was ready.
     *
     * @param tables tables written to their end and synced
     * @param deletedLogs log files deleted
     */
    public record Flushed(int tables, int deletedLogs) {
    }

    /** @param calls only up to this place in the disk's record */
    public Flushed flushed(int calls) {
        Set<String> begun = new HashSet<>();
        int tables = 0;
        int deleted = 0;
        for (String line : disk.recordBefore(calls, calls - callsAtStart)) {
            if (line.startsWith("create table-")) {
                begun.add(line.substring(line.indexOf("(file ") + 1, line.length() - 1));
            } else if (line.startsWith("sync of file") && line.endsWith(" ended") && begun.remove(line.substring(8, line.length() - 6))) {
                tables++;
            } else if (line.startsWith("delete wal-")) {
                deleted++;
            }
        }
        return new Flushed(tables, deleted);
    }

    /** Records something that happens now, such as a reply that is about to leave. */
    public void note(Object what) {
        disk.note(what);
    }

    /** The next sync of a file fails. */
    public void failNextSync() {
        disk.failSyncs(1);
    }

    /** The next manifest gets its name, and the sync that would make it safe fails. */
    public void failSyncAfterTheNextManifest() {
        disk.failDirectorySyncAfterRenameTo("MANIFEST");
    }

    /** What the log records behind {@code seq} and up to {@code through} take, as the log's gate counts them. */
    public long bytes(long seq, long through) {
        return bytesThrough.get(through) - bytesThrough.get(seq);
    }

    /**
     * What the next process finds if this one dies now: every byte that was written, synced or not. The record of the disk goes on, so a
     * power failure of the new machine can still take what was never synced. This one may go on; nobody hears of it any more.
     */
    public Crashed afterProcessCrash() {
        return new Crashed(disk.afterProcessCrash());
    }

    /** A machine whose process has died, before the next start. */
    public final class Crashed {
        private final PowerLossDisk left;

        private Crashed(PowerLossDisk left) {
            this.left = left;
        }

        /** The lines of the disk's record so far. */
        public int calls() {
            return left.calls();
        }

        /** The place in the disk's record at which the process died. */
        Cut cut() {
            return new Cut(left.cutAt(left.calls()));
        }

        /** What the tables hold that the next process finds. */
        public TablesAlone tables() throws IOException {
            return TablesAlone.read(left);
        }

        /** Everything noted before the process died. */
        public List<Object> notes() {
            return cut().notes();
        }

        public PowerLossMachine restart() throws IOException {
            return new PowerLossMachine(left, settings, syncNanos, bytesThrough);
        }
    }

    /**
     * What the next process finds if this one died after {@code calls} lines of the disk's record.
     *
     * @param inTheNext it died in the middle of the next line, if that is a write
     */
    public Crashed processCrashAt(int calls, boolean inTheNext) {
        return new Crashed(disk.afterProcessCrashAt(calls, inTheNext));
    }

    /**
     * Waits until every frozen memtable is in a table that the manifest lists, and the log files that are no longer needed are deleted.
     * At {@code everysec} that includes the wait for the sync of the log that a flush needs.
     */
    public void awaitFlushes() throws InterruptedException {
        ((LogCommitStage) log.stage()).flusher().await(f -> f.waiting() == 0 && f.isIdle() || f.isStopped());
    }

    /** This process, killed when a flush had given the new manifest its name, and before that name was synced; one of these places. */
    public Optional<Crashed> killedAfterARename(Random random) {
        List<String> lines = disk.recordBefore(calls(), calls() - callsAtStart);
        List<Integer> places = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("rename MANIFEST")) {
                places.add(callsAtStart + i + 1);
            }
        }
        return places.isEmpty() ? Optional.empty() : Optional.of(processCrashAt(places.get(random.nextInt(places.size())), false));
    }

    private Recovered recover(PowerLossDisk left) {
        TablesAlone tables;
        try {
            tables = TablesAlone.read(left);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // the list of names of a simulated disk
        }
        try {
            DurableLog found = open(left, settings, warning -> { });
            StartState state = found.state();
            List<Content> contents = contents(state.store());
            found.stage().close();
            return new Recovered(null, state.lastSeq(), found.checkpoint(), state.lastTime(), contents, tables);
        } catch (StartRefusedException e) {
            return Recovered.not(e.getMessage(), tables);
        } catch (IOException | RuntimeException e) { // no start either
            return Recovered.not("it failed: " + e, tables);
        }
    }

    /**
     * A power failure after each call that changes the disk, in order; if notes follow the call, after them, when the most had been
     * promised. A cut is valid only during its call.
     */
    public void forEachCut(Consumer<Cut> each) {
        disk.forEachDifferentCut(cut -> each.accept(new Cut(cut)));
    }

    public Cut cutAt(int calls) {
        return new Cut(disk.cutAt(calls));
    }

    /** How many places there are for a power failure so far, without the one before the first call. */
    public int calls() {
        return disk.calls();
    }

    /** Of them, the first at which this server was ready. */
    public int callsAtStart() {
        return callsAtStart;
    }

    /** A power failure at one place. */
    public final class Cut {
        private final PowerCut cut;

        private Cut(PowerCut cut) {
            this.cut = cut;
        }

        public int calls() {
            return cut.calls();
        }

        /** What had been noted, in order. */
        public List<Object> notes() {
            return cut.notes();
        }

        public int loosePieces() {
            return cut.loosePieces();
        }

        /** Every state it can leave, if there are few loose pieces ({@link PowerCut#all}). */
        public void all(Consumer<LeftOver> each) {
            cut.all(state -> each.accept(new LeftOver(state)));
        }

        /** The states that are tried if there are too many ({@link PowerCut#usual}). */
        public List<LeftOver> usual(Random random) {
            return cut.usual(random).stream().map(LeftOver::new).toList();
        }

        /** A random state with a torn sector ({@link PowerCut#tornSector}). */
        public Optional<LeftOver> torn(Random random) {
            return cut.tornSector(random).map(LeftOver::new);
        }

        public LeftOver nothingKept() {
            return new LeftOver(cut.nothingKept());
        }

        /** A drive that destroyed synced bytes, which no guarantee covers ({@link PowerCut#harmedSector}). */
        public Optional<LeftOver> harmed(Random random) {
            return cut.harmedSector(random).map(LeftOver::new);
        }

        /** The last lines of the disk's record before the failure. */
        public List<String> lastCalls(int most) {
            return disk.recordBefore(cut.calls(), most);
        }
    }

    /** What a power failure left on the disk. */
    public final class LeftOver {
        private final DiskState state;

        private LeftOver(DiskState state) {
            this.state = state;
        }

        public String what() {
            return state.what();
        }

        /** The file with a torn sector, or null. */
        public String torn() {
            return state.torn();
        }

        public boolean oldBlocks() {
            return state.oldBlocks();
        }

        /** Starts the log on it, and closes it again. */
        public Recovered recover() {
            return PowerLossMachine.this.recover(state.disk());
        }

        /** What the tables that are left hold. */
        public TablesAlone tables() throws IOException {
            return TablesAlone.read(state.disk());
        }

        /** The machine after the power is back. */
        public PowerLossMachine restart() throws IOException {
            return new PowerLossMachine(state.disk(), settings, syncNanos, bytesThrough);
        }

        /** Writes the disk's files into a real directory, to look at them. */
        public void save(Path directory) throws IOException {
            Files.createDirectories(directory);
            for (Map.Entry<String, byte[]> file : state.files().entrySet()) {
                Files.write(directory.resolve(file.getKey()), file.getValue());
            }
        }
    }

    /** Everything in a store, expired or not. */
    static List<Content> contents(CommittedStore store) {
        List<Content> contents = new ArrayList<>();
        store.forEach((key, found) -> {
            List<byte[]> list = null;
            TreeMap<Key, byte[]> hash = null;
            if (found.list() != null) {
                ListHeader header = found.list();
                byte[][] elements = new byte[Math.toIntExact(header.length())][];
                store.range(key, header.generation(), header.head(), header.tail(), elements, 0);
                list = Arrays.asList(elements);
            } else if (found.hash() != null) {
                hash = new TreeMap<>();
                store.fields(key, found.hash().generation(), hash::put);
            }
            contents.add(new Content(key, found.value(), list, hash, found.at()));
        });
        return contents;
    }

    /** The log's stage; it notes each report before it passes it on, and counts the bytes of each record. */
    private final class NotingStage implements CommitStage {
        @Override
        public void start(CommitListener listener) {
            log.stage().start(new CommitListener() {
                @Override
                public void committedThrough(long seq) {
                    disk.note(new Committed(seq, log.stage().logInfo().durableSeq()));
                    listener.committedThrough(seq);
                }

                @Override
                public void failedFrom(long seq, Throwable cause) {
                    disk.note(new Failed(seq));
                    listener.failedFrom(seq, cause);
                }
            });
        }

        @Override
        public void submit(CommitRecord record) {
            long size = LogWriter.bytesOf(EffectCodec.toLog(record));
            bytesThrough.put(record.seq(), bytesThrough.get(record.seq() - 1) + size);
            log.stage().submit(record);
        }

        @Override
        public void close() {
            log.stage().close();
        }

        @Override
        public LogInfo logInfo() {
            return log.stage().logInfo();
        }
    }
}
