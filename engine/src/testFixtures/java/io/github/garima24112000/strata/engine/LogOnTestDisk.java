package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.LogSettings;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

/**
 * A recovered log on a disk in memory whose syncs a test can hold or make fail, for tests of this module and of the server,
 * which does not see {@code storage}. A new log each time: {@link #restart} is what the next process finds.
 */
public final class LogOnTestDisk {
    /** Small files, so that a few records reach the start of a new one. */
    static final LogSettings SMALL = new LogSettings(1000, 1024);
    static final long NO_LIMIT = Long.MAX_VALUE;

    private final LogLimits limits;
    private final MemtableLimits memtables;
    /** Stands still, so a sync that is not asked for never comes; not used at the level {@code always}. */
    final ManualLogClock clock = new ManualLogClock();

    final PowerLossDisk disk;
    final GatedDisk gate;
    /** What the log warned about. */
    public final List<String> warnings = new CopyOnWriteArrayList<>();
    public final DurableLog log;

    LogOnTestDisk(PowerLossDisk disk, LogSettings settings, long maxDiskBytes, UnaryOperator<Directory> between)
            throws IOException {
        this(disk, settings, LogLimits.of(LogLevel.ALWAYS, maxDiskBytes), between);
    }

    LogOnTestDisk(PowerLossDisk disk, LogSettings settings, LogLimits limits, UnaryOperator<Directory> between)
            throws IOException {
        this(disk, settings, limits, null, between);
    }

    /** @param memtables null for none: then no tables are written */
    LogOnTestDisk(PowerLossDisk disk, LogSettings settings, LogLimits limits, MemtableLimits memtables, UnaryOperator<Directory> between)
            throws IOException {
        this.limits = limits;
        this.memtables = memtables;
        this.disk = disk;
        this.gate = new GatedDisk(disk);
        this.log = DurableLog.openIn(between.apply(gate), settings, limits, memtables, clock, StartState.empty(), warnings::add);
    }

    public static LogOnTestDisk create() throws IOException {
        return create(LogLevel.ALWAYS);
    }

    public static LogOnTestDisk create(LogLevel level) throws IOException {
        return create(LogLimits.of(level, NO_LIMIT));
    }

    /** With one log file whatever is written, so that only the sync thread syncs. */
    public static LogOnTestDisk createWithOneFile(LogLevel level) throws IOException {
        return new LogOnTestDisk(new PowerLossDisk(), new LogSettings(1L << 40, 1 << 16), LogLimits.of(level, NO_LIMIT),
                UnaryOperator.identity());
    }

    /** As {@link #createWithOneFile(LogLevel)}, and closing gives up on the disk after {@code closeWithin}. */
    public static LogOnTestDisk createWithOneFile(LogLevel level, Duration closeWithin) throws IOException {
        return new LogOnTestDisk(new PowerLossDisk(), new LogSettings(1L << 40, 1 << 16),
                LogLimits.of(level, NO_LIMIT).withCloseWithin(closeWithin), UnaryOperator.identity());
    }

    /** How long the production server's log waits for the disk when it closes. */
    public static Duration productionCloseLimit() {
        return LogLimits.of(LogLevel.ALWAYS, NO_LIMIT).closeWithin();
    }

    static LogOnTestDisk create(LogLimits limits) throws IOException {
        return new LogOnTestDisk(new PowerLossDisk(), SMALL, limits, UnaryOperator.identity());
    }

    /** With memtables that are written into tables. */
    static LogOnTestDisk create(LogLevel level, MemtableLimits memtables) throws IOException {
        return new LogOnTestDisk(new PowerLossDisk(), SMALL, LogLimits.of(level, NO_LIMIT), memtables, UnaryOperator.identity());
    }

    Flusher flusher() {
        return ((LogCommitStage) log.stage()).flusher();
    }

    /** Moves the time by which the log syncs, warns and stops. */
    public void advance(Duration by) {
        clock.advance(by);
    }

    public LogInfo info() {
        return log.stage().logInfo();
    }

    /** From now on no sync returns, so at the level {@code always} nothing is committed, until {@link #release}. */
    public void hold() {
        gate.hold();
    }

    /** From now on no write returns, so nothing is committed at any level, until {@link #release}. */
    public void holdWrites() {
        gate.hold(Kind.WRITE);
    }

    public void release() {
        gate.release();
    }

    /** Lets the syncs go on, and not the writes. */
    public void releaseSyncs() {
        gate.release(Kind.FORCE);
    }

    /** How many calls to the disk are held now. */
    public int heldCalls() {
        return gate.heldCalls();
    }

    /** Whether the log waits for a sync before it writes or acknowledges more. */
    public boolean isGateClosed() {
        return ((LogCommitStage) log.stage()).isGateClosed();
    }

    public void awaitHeld() throws InterruptedException {
        gate.awaitHeld();
    }

    public void failNextWrite() {
        gate.failNext(Kind.WRITE);
    }

    /** The next sync works, and the one after it fails. */
    public void failSecondSync() {
        gate.failAfter(1, Kind.FORCE);
    }

    public void failNextSync() {
        gate.failNext(Kind.FORCE);
    }

    /** Recovers what the disk holds now: after a power failure only what was synced, otherwise everything written. */
    public LogOnTestDisk restart(boolean powerFailure) throws IOException {
        return new LogOnTestDisk(gate.between(powerFailure ? disk::afterPowerLoss : disk::afterProcessCrash), SMALL, limits, memtables,
                UnaryOperator.identity());
    }
}
