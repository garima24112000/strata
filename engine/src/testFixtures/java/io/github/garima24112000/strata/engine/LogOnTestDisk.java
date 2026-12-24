package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.ForgetfulDisk;
import io.github.garima24112000.strata.storage.GatedDisk;
import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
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
    /** Stands still, so a sync that is not asked for never comes; not used at the level {@code always}. */
    final ManualLogClock clock = new ManualLogClock();

    final ForgetfulDisk disk;
    final GatedDisk gate;
    /** What the log warned about. */
    public final List<String> warnings = new CopyOnWriteArrayList<>();
    public final DurableLog log;

    LogOnTestDisk(ForgetfulDisk disk, LogSettings settings, long maxLogBytes, UnaryOperator<Directory> between)
            throws IOException {
        this(disk, settings, LogLimits.of(LogLevel.ALWAYS, maxLogBytes), between);
    }

    LogOnTestDisk(ForgetfulDisk disk, LogSettings settings, LogLimits limits, UnaryOperator<Directory> between)
            throws IOException {
        this.limits = limits;
        this.disk = disk;
        this.gate = new GatedDisk(disk);
        this.log = DurableLog.openIn(between.apply(gate), settings, limits, clock, StartState.empty(), warnings::add);
    }

    public static LogOnTestDisk create() throws IOException {
        return create(LogLevel.ALWAYS);
    }

    public static LogOnTestDisk create(LogLevel level) throws IOException {
        return create(LogLimits.of(level, NO_LIMIT));
    }

    static LogOnTestDisk create(LogLimits limits) throws IOException {
        return new LogOnTestDisk(new ForgetfulDisk(), SMALL, limits, UnaryOperator.identity());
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

    public void awaitHeld() throws InterruptedException {
        gate.awaitHeld();
    }

    public void failNextWrite() {
        gate.failNext(Kind.WRITE);
    }

    public void failNextSync() {
        gate.failNext(Kind.FORCE);
    }

    /** Recovers what the disk holds now: after a power failure only what was synced, otherwise everything written. */
    public LogOnTestDisk restart(boolean powerFailure) throws IOException {
        return new LogOnTestDisk(gate.between(powerFailure ? disk::afterPowerLoss : disk::afterProcessCrash), SMALL, limits,
                UnaryOperator.identity());
    }
}
