package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.ForgetfulDisk;
import io.github.garima24112000.strata.storage.GatedDisk;
import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
import java.io.IOException;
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

    final ForgetfulDisk disk;
    final GatedDisk gate;
    /** What the log warned about. */
    public final List<String> warnings = new CopyOnWriteArrayList<>();
    public final DurableLog log;

    LogOnTestDisk(ForgetfulDisk disk, LogSettings settings, long maxLogBytes, UnaryOperator<Directory> between)
            throws IOException {
        this.disk = disk;
        this.gate = new GatedDisk(disk);
        this.log = DurableLog.open(between.apply(gate), settings, maxLogBytes, StartState.empty(), warnings::add);
    }

    LogOnTestDisk(ForgetfulDisk disk) throws IOException {
        this(disk, SMALL, NO_LIMIT, UnaryOperator.identity());
    }

    public static LogOnTestDisk create() throws IOException {
        return new LogOnTestDisk(new ForgetfulDisk());
    }

    /** From now on no sync returns, so nothing is committed, until {@link #release}. */
    public void hold() {
        gate.hold();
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
        return new LogOnTestDisk(gate.between(powerFailure ? disk::afterPowerLoss : disk::afterProcessCrash));
    }
}
