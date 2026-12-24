package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.LogCut;
import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.OpenedLog;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * A log directory after recovery (ADR-004, section 8): the state of every write in it, and the stage that appends the
 * next ones. Both go to one executor.
 *
 * @param stage has the directory locked until it is closed, also if it is never started
 * @param records how many log records were read
 */
public record DurableLog(StartState state, CommitStage stage, long records) {
    /** A new log file starts when the next record would make this one larger. */
    public static final long DEFAULT_SEGMENT_BYTES = LogSettings.DEFAULT.segmentBytes();

    /**
     * Locks the directory, which is created if it is missing, and recovers it.
     *
     * @param maxLogBytes the log stops accepting writes instead of growing beyond this
     * @param segmentBytes {@link #DEFAULT_SEGMENT_BYTES}, except in tests that need many files
     * @param info gets one line about what was found
     * @param warnings gets a line for an interrupted write that was cut, and later for a stalled disk or a failure of the log
     * @throws IOException if the server must not start with this directory; the message says why
     */
    public static DurableLog open(Path path, LogLevel level, long maxLogBytes, long segmentBytes, Consumer<String> info,
            Consumer<String> warnings) throws IOException {
        RealDirectory directory = RealDirectory.open(path, warnings);
        long started = System.nanoTime();
        DurableLog log = openIn(directory, new LogSettings(segmentBytes, LogSettings.DEFAULT.bufferBytes()),
                LogLimits.of(level, maxLogBytes), LogClock.SYSTEM, StartState.empty(), warnings);
        info.accept("log in " + directory.path() + ": " + (log.records == 0 ? "new and empty" : log.records
                + " records recovered, through seq " + log.state.lastSeq() + ", in "
                + (System.nanoTime() - started) / 1_000_000 + " ms"));
        return log;
    }

    /**
     * @param base what the store already holds, before the log is applied to it
     * @param directory closed by the stage, or here if this throws
     */
    static DurableLog openIn(Directory directory, LogSettings settings, LogLimits limits, LogClock clock, StartState base,
            Consumer<String> warnings) throws IOException {
        boolean ready = false;
        try {
            OpenedLog opened = WriteAheadLog.open(directory, settings,
                    (seq, time, count, effects) -> replay(base, seq, time, count, effects));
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
            StartState state = new StartState(base.store(), opened.lastSeq(), Math.max(base.lastTime(), opened.lastTime()));
            ready = true;
            return new DurableLog(state, new LogCommitStage(opened.writer(), directory, limits, clock, warnings),
                    opened.records());
        } finally {
            if (!ready) {
                directory.close();
            }
        }
    }

    /**
     * Applies one record as its commit did. Never looks at a clock (ADR-009, E-1): an effect whose expiry has passed is
     * applied too, because a later record may need the entry.
     */
    private static void replay(StartState base, long seq, long time, int count, ByteBuffer effects) throws IOException {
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
    }
}
