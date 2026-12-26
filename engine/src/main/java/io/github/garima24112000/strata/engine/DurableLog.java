package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.LogCut;
import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.OpenedLog;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.RecordHandler;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.TableEntry;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * A directory after recovery (ADR-004, section 8; ADR-011, section 7): the state of every write in it, from its tables and its log, and
 * the stage that appends the next ones. Both go to one executor.
 *
 * @param stage has the directory locked until it is closed, also if it is never started
 * @param records how many log records were read
 * @param checkpoint K: the writes up to this seq came from tables; 0 if there are none
 */
public record DurableLog(StartState state, CommitStage stage, long records, long checkpoint) {
    /** A new log file starts when the next record would make this one larger. */
    public static final long DEFAULT_SEGMENT_BYTES = LogSettings.DEFAULT.segmentBytes();

    /**
     * Locks the directory, which is created if it is missing, and recovers it.
     *
     * @param maxDiskBytes no more writes are accepted instead of letting log files and tables grow beyond this
     * @param segmentBytes {@link #DEFAULT_SEGMENT_BYTES}, except in tests that need many files
     * @param memtables when committed writes go into tables; null for never. Tables that are there already are read in both cases
     * @param info gets one line about what was found
     * @param warnings gets a line for an interrupted write that was cut, and later for a stalled disk or a failure of the log
     * @throws IOException if the server must not start with this directory; the message says why
     */
    public static DurableLog open(Path path, LogLevel level, long maxDiskBytes, long segmentBytes, MemtableLimits memtables,
            Consumer<String> info, Consumer<String> warnings) throws IOException {
        return open(path, UnaryOperator.identity(), level, maxDiskBytes, segmentBytes, memtables, info, warnings);
    }

    /** @param between stands between the log and the real directory, for tests */
    static DurableLog open(Path path, UnaryOperator<Directory> between, LogLevel level, long maxDiskBytes, long segmentBytes,
            MemtableLimits memtables, Consumer<String> info, Consumer<String> warnings) throws IOException {
        RealDirectory directory = RealDirectory.open(path, warnings);
        long started = System.nanoTime();
        DurableLog log = openIn(between.apply(directory), new LogSettings(segmentBytes, LogSettings.DEFAULT.bufferBytes()),
                LogLimits.of(level, maxDiskBytes), memtables, LogClock.SYSTEM, StartState.empty(), warnings);
        info.accept("log in " + directory.path() + ": " + (log.records == 0 ? "new and empty" : log.records
                + " records recovered, through seq " + log.state.lastSeq()
                + (log.checkpoint == 0 ? "" : ", those up to seq " + log.checkpoint + " from tables") + ", in "
                + (System.nanoTime() - started) / 1_000_000 + " ms"));
        return log;
    }

    /**
     * @param base what the store already holds, before the log is applied to it; nothing if the directory has tables
     * @param directory closed by the stage, or here if this throws
     */
    static DurableLog openIn(Directory directory, LogSettings settings, LogLimits limits, MemtableLimits memtableLimits, LogClock clock,
            StartState base, Consumer<String> warnings) throws IOException {
        boolean ready = false;
        try {
            Recovery recovery = new Recovery(base, memtableLimits != null);
            OpenedLog opened = WriteAheadLog.open(directory, settings, recovery);
            if (opened.lastSeq() < base.lastSeq()) {
                throw new StartRefusedException("the log ends at seq " + opened.lastSeq() + ", before the data it belongs to (seq "
                        + base.lastSeq() + ")");
            }
            LogCut cut = opened.cut();
            if (cut != null) {
                warnings.accept("cut " + cut.bytes() + " bytes after the last good record of " + cut.file() + " (offset "
                        + cut.offset() + ", from seq " + cut.seq() + " on): " + cut.reason()
                        + ". A write that was interrupted leaves this");
            }
            long lastTime = Math.max(Math.max(base.lastTime(), opened.lastTime()), opened.tables().clockFloor());
            Flusher flusher = null;
            Memtables memtables = null;
            if (memtableLimits != null) {
                flusher = new Flusher(opened.tables(), opened.writer(), memtableLimits.flushThreads(), memtableLimits.maxFrozen());
                memtables = new Memtables(memtableLimits, base.store(), recovery.unflushed, flusher);
                if (memtables.mustFreeze()) {
                    memtables.freeze(lastTime);
                }
            }
            StartState state = new StartState(base.store(), opened.lastSeq(), lastTime, memtables);
            ready = true;
            return new DurableLog(state, new LogCommitStage(opened.writer(), opened.tables(), directory, limits, clock, warnings, flusher),
                    opened.records(), opened.tables().checkpoint());
        } finally {
            if (!ready) {
                directory.close();
            }
        }
    }

    /** Fills the store as the start reads the directory. */
    private static final class Recovery implements RecordHandler {
        private final StartState base;
        private final TableLoader loader = new TableLoader();
        private final boolean keepsMemtable;
        /** The changes of the records above the checkpoint. Not frozen here, however large: nothing may be written yet. */
        private Memtable unflushed;

        private Recovery(StartState base, boolean keepsMemtable) {
            this.base = base;
            this.keepsMemtable = keepsMemtable;
        }

        @Override
        public void entry(TableEntry entry) throws IOException {
            loader.entry(entry);
        }

        @Override
        public void tablesRead(long checkpoint) throws IOException {
            if (checkpoint > 0 && base.lastSeq() > 0) {
                throw new IllegalStateException("a store that is not empty, and tables");
            }
            loader.putInto(base.store());
            if (keepsMemtable) {
                unflushed = new Memtable(Math.max(base.lastSeq(), checkpoint) + 1);
            }
        }

        /**
         * Applies one record as its commit did. Never looks at a clock (ADR-009, E-1): an effect whose expiry has passed is
         * applied too, because a later record may need the entry.
         */
        @Override
        public void record(long seq, long time, int count, ByteBuffer effects) throws IOException {
            if (seq <= base.lastSeq()) {
                return; // the store has it, and perhaps later ones that this would undo
            }
            CommitRecord record = new CommitRecord(seq, time, EffectCodec.read(seq, count, effects), 0);
            try {
                base.store().apply(record);
            } catch (IllegalStateException e) {
                throw new StartRefusedException("the log record of seq " + seq + " does not fit the records before it: "
                        + e.getMessage() + ". Nothing was changed.");
            }
            if (unflushed != null) {
                unflushed.apply(record, base.store());
            }
        }
    }
}
