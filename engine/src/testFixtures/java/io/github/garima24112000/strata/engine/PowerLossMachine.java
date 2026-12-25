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
    /** @param maxUnsyncedBytes B, at {@link LogLevel#EVERYSEC} */
    public record Settings(LogLevel level, long segmentBytes, long maxUnsyncedBytes) {
        /** What the production server has. */
        public static Settings production(LogLevel level) {
            return new Settings(level, LogSettings.DEFAULT.segmentBytes(), LogLimits.of(level, Long.MAX_VALUE).maxUnsyncedBytes());
        }
    }

    /** Noted when recovery has ended: the server goes on after this seq. */
    public record Began(long lastSeq) {
    }

    /** Noted just before the server hears that everything up to this seq is committed. */
    public record Committed(long seq) {
    }

    /** Noted just before the server hears that a write or a sync failed at this seq. */
    public record Failed(long seq) {
    }

    /** One key of a recovered store: a string, a list or a hash, the others being null, and its expiry. */
    public record Content(Key key, byte[] string, List<byte[]> list, TreeMap<Key, byte[]> hash, long at) {
    }

    /** @param refused why the server did not start, or null; then the rest is what it found */
    public record Recovered(String refused, long lastSeq, List<Content> contents) {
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
                LogLimits.of(settings.level(), Long.MAX_VALUE).withMaxUnsyncedBytes(settings.maxUnsyncedBytes()), LogClock.SYSTEM, StartState.empty(),
                warnings);
    }

    /** The log, for one server. */
    public CommitStage stage() {
        return stage;
    }

    public StartState state() {
        return log.state();
    }

    /** Records something that happens now, such as a reply that is about to leave. */
    public void note(Object what) {
        disk.note(what);
    }

    /** The next sync of a file fails. */
    public void failNextSync() {
        disk.failSyncs(1);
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

        /** Everything noted before the process died. */
        public List<Object> notes() {
            return left.cutAt(left.calls()).notes();
        }

        public PowerLossMachine restart() throws IOException {
            return new PowerLossMachine(left, settings, syncNanos, bytesThrough);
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

        /** Starts the log on it, and closes it again. */
        public Recovered recover() {
            try {
                DurableLog found = open(state.disk(), settings, warning -> { });
                List<Content> contents = contents(found.state().store());
                found.stage().close();
                return new Recovered(null, found.state().lastSeq(), contents);
            } catch (StartRefusedException e) {
                return new Recovered(e.getMessage(), 0, null);
            } catch (IOException | RuntimeException e) { // no start either
                return new Recovered("it failed: " + e, 0, null);
            }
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

    private static List<Content> contents(CommittedStore store) {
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
                    disk.note(new Committed(seq));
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
