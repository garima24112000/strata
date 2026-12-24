package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.CommitStageContract.Recorder;
import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Closing the log while its disk does not answer (ADR-004, section 6): every submitted write is reported as committed or
 * failed before {@code close} returns, and a call to the disk that returns later changes nothing.
 */
class LogStalledCloseTest {
    private static final Duration SHORT = Duration.ofMillis(300);

    private static CommitRecord put(long seq) {
        return new CommitRecord(seq, seq, List.of(new Effect.Put(Cmd.key("k" + seq), new byte[300], Expiry.NONE)), 1);
    }

    private static void await(String what, BooleanSupplier condition) {
        long end = System.nanoTime() + Harness.LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timed out waiting for: " + what);
            Thread.onSpinWait();
        }
    }

    private static Recorder start(LogOnTestDisk log) throws InterruptedException {
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(10);
        log.log.stage().start(recorder);
        log.log.stage().submit(put(1));
        recorder.awaitCommitted(1);
        return recorder;
    }

    /** The write itself hangs, at both levels. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void whatIsLeftFailsAndALateWriteIsNotReported(LogLevel level) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.createWithOneFile(level, SHORT);
        Recorder recorder = start(log);
        log.gate.hold(Kind.WRITE);
        log.log.stage().submit(put(2));
        log.awaitHeld();
        log.log.stage().submit(put(3));
        log.log.stage().close();
        assertEquals(List.of("committed 1", "failed 2"), recorder.reports, "before close returns");
        assertTrue(log.warnings.getLast().contains("the outcome of the writes from seq 2 on is unknown"), log.warnings.toString());

        log.release();
        await("the late write is on the disk", () -> log.gate.between(() -> log.info().durableSeq() >= 1 && lastSeq(log) == 2));
        assertEquals(List.of(), recorder.problems());
        assertEquals(List.of("committed 1", "failed 2"), recorder.reports, "a late write is not reported");
    }

    private static long lastSeq(LogOnTestDisk log) {
        try {
            return LogKit.recover(log.disk.afterProcessCrash()).state().lastSeq();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Everything is acknowledged and only the sync hangs: nothing is left to fail, and the log says what is at risk. */
    @Test
    void acknowledgedWritesAreNotFailedByAHangingSync() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.createWithOneFile(LogLevel.EVERYSEC, SHORT);
        log.hold();
        Recorder recorder = start(log);
        log.log.stage().submit(put(2));
        recorder.awaitCommitted(2);
        log.log.stage().close();
        assertEquals(List.of(), recorder.problems());
        assertEquals(List.of("committed 1", "committed 2"), recorder.reports);
        assertTrue(log.warnings.getLast().contains("the acknowledged writes from seq 1 to 2 are written but not known to be on the disk"),
                log.warnings.toString());
        assertEquals(2, log.restart(false).log.state().lastSeq(), "the end of the process loses nothing acknowledged");
        assertEquals(0, log.restart(true).log.state().lastSeq(), "a power failure can");
        log.release();
    }
}
