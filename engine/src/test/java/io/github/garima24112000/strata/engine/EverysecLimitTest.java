package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.CommitStageContract.Recorder;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.LogWriter;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * What {@code everysec} may lose, and what it does while the disk does not answer (ADR-004, section 6). The disk is held by
 * the test and the time is moved by it, so nothing here waits for real seconds.
 */
class EverysecLimitTest {
    private static final long B = 2_000;
    private static final LogLimits SMALL_B = LogLimits.of(LogLevel.EVERYSEC, LogOnTestDisk.NO_LIMIT).withMaxUnsyncedBytes(B);
    private static final LogLimits PRODUCTION = LogLimits.of(LogLevel.EVERYSEC, LogOnTestDisk.NO_LIMIT);

    private final Recorder recorder = new Recorder();
    private LogOnTestDisk log;
    private LogCommitStage stage;

    private void open(LogLimits limits) throws IOException {
        log = new LogOnTestDisk(new PowerLossDisk(), LogKit.ONE_FILE, limits, UnaryOperator.identity());
        stage = (LogCommitStage) log.log.stage();
    }

    private void start(LogLimits limits) throws IOException {
        open(limits);
        stage.start(recorder);
    }

    private static CommitRecord put(long seq, int valueBytes) {
        return new CommitRecord(seq, seq, List.of(new Effect.Put(Cmd.key("k" + seq), new byte[valueBytes], Expiry.NONE)), 1);
    }

    private static long size(CommitRecord record) {
        return LogWriter.bytesOf(EffectCodec.toLog(record));
    }

    private void submit(CommitRecord record) {
        recorder.highestSubmitted.set(record.seq());
        stage.submit(record);
    }

    private long committed() {
        recorder.lock.lock();
        try {
            return recorder.lastCommitted;
        } finally {
            recorder.lock.unlock();
        }
    }

    private static void await(String what, BooleanSupplier condition) {
        long end = System.nanoTime() + Harness.LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timed out waiting for: " + what);
            Thread.onSpinWait();
        }
    }

    /** Commits record 1, and holds the sync that starts 1 s later. */
    private void stallAfterOneWrite() throws Exception {
        log.hold();
        submit(put(1, 100));
        recorder.awaitCommitted(1);
        log.advance(Duration.ofSeconds(1));
        log.awaitHeld();
    }

    private void closeAndCheck(long last) throws IOException {
        log.release();
        stage.close();
        assertEquals(List.of(), recorder.problems());
        assertEquals(last, committed());
        assertEquals(last, log.restart(true).log.state().lastSeq(), "closing syncs everything");
    }

    // ---- bytes

    /** Planted W12. At every report: what was acknowledged, against what a power failure at that moment would leave. */
    @Test
    void unsyncedBytesNeverExceedTheLimitOnAStalledDisk() throws Exception {
        int records = 200;
        List<Long> endOf = new ArrayList<>(List.of(0L)); // the log bytes of all records up to a seq
        for (long seq = 1; seq <= records; seq++) {
            endOf.add(endOf.getLast() + size(put(seq, 50 + (int) (seq * 37 % 300))));
        }
        List<String> problems = new ArrayList<>();
        open(SMALL_B);
        stage.start(new CommitListener() {
            @Override
            public void committedThrough(long seq) { // on the log thread, so nothing is written meanwhile
                recorder.committedThrough(seq);
                try {
                    long kept = LogKit.recover(log.gate.between(log.disk::afterPowerLoss)).state().lastSeq();
                    long lost = endOf.get((int) seq) - endOf.get((int) Math.min(seq, kept));
                    if (lost > B) {
                        problems.add("seq " + seq + " was acknowledged with " + lost + " bytes not synced");
                    }
                } catch (IOException e) {
                    problems.add(e.toString());
                }
            }

            @Override
            public void failedFrom(long seq, Throwable cause) {
                problems.add("failed from " + seq + ": " + cause);
            }
        });
        log.hold();
        for (long seq = 1; seq <= records; seq++) {
            submit(put(seq, 50 + (int) (seq * 37 % 300)));
        }
        await("the gate closes, or everything is acknowledged", () -> stage.isGateClosed() || committed() == records);
        int last = (int) committed();
        LogInfo info = log.info();
        assertTrue(last < records && endOf.get(last) <= B, "acknowledged through " + last + ", " + endOf.get(last) + " bytes, nothing synced");
        assertTrue(endOf.get(last + 1) > B, "and it does not stop earlier than it must");
        assertEquals(endOf.get(last), info.unsyncedBytes());
        assertEquals(0, info.durableSeq());

        log.release();
        recorder.awaitCommitted(records);
        assertEquals(List.of(), problems);
        assertTrue(log.info().maxUnsyncedBytes() <= B, log.info().toString());
        closeAndCheck(records);
    }

    @Test
    void aRecordLargerThanTheLimitIsAcknowledgedOnlyAfterItsSync() throws Exception {
        start(SMALL_B);
        log.hold();
        submit(put(1, 100));
        submit(put(2, 5_000));
        submit(put(3, 100));
        await("the gate closes behind the first", () -> committed() == 1 && stage.isGateClosed() || committed() > 1);
        assertEquals(1, committed());
        log.release();
        recorder.awaitCommitted(3);
        assertTrue(log.info().maxUnsyncedBytes() < 500, "the large one never counted: " + log.info());
        assertTrue(log.info().durableSeq() >= 2);
        closeAndCheck(3);
    }

    // ---- syncs

    @Test
    void aSyncStartsWhenTheOldestWriteIsOneSecondOldOrHalfTheLimitIsUsed() throws Exception {
        start(SMALL_B);
        submit(put(1, 100));
        recorder.awaitCommitted(1);
        log.advance(Duration.ofMillis(999));
        submit(put(2, 100));
        recorder.awaitCommitted(2);
        assertEquals(new LogInfo(LogLevel.EVERYSEC, 0, size(put(1, 100)) * 2, size(put(1, 100)) * 2, 999, 999, false,
                LogKit.HEADER + size(put(1, 100)) * 2, 1, 0, 0, 0, 0, false), log.info());
        log.advance(Duration.ofMillis(1));
        await("the sync", () -> log.info().durableSeq() == 2);
        assertEquals(0, log.info().unsyncedBytes());
        assertEquals(0, log.info().oldestUnsyncedMillis());
        assertEquals(1000, log.info().maxOldestUnsyncedMillis());

        submit(put(3, 1_000)); // the time stands still now
        await("the sync", () -> log.info().durableSeq() == 3);
        closeAndCheck(3);
    }

    /** Planted W14. */
    @Test
    void aRecordWrittenDuringASyncIsNotCountedAsSynced() throws Exception {
        start(PRODUCTION);
        stallAfterOneWrite();
        submit(put(2, 100));
        recorder.awaitCommitted(2); // a running sync does not hold up a reply
        assertEquals(0, log.info().durableSeq());
        log.release();
        await("the sync ends", () -> log.info().durableSeq() != 0);
        assertEquals(1, log.info().durableSeq(), "it began before record 2 was written");
        assertEquals(size(put(2, 100)), log.info().unsyncedBytes());
        closeAndCheck(2);
    }

    // ---- age

    /** Planted W13. */
    @Test
    void newWritesStopAtTStop() throws Exception {
        start(PRODUCTION);
        stallAfterOneWrite();
        log.advance(Duration.ofMillis(8_999));
        submit(put(2, 100));
        recorder.awaitCommitted(2);
        assertEquals(9_999, log.info().oldestUnsyncedMillis());
        log.advance(Duration.ofMillis(1));
        submit(put(3, 100));
        await("the gate closes, or 3 is acknowledged", () -> stage.isGateClosed() || committed() == 3);
        assertEquals(2, committed(), "the oldest unsynced write is 10 s old");
        log.advance(Duration.ofSeconds(4));
        assertEquals(14_000, log.info().oldestUnsyncedMillis());
        log.release();
        recorder.awaitCommitted(3);
        assertEquals(14_000, log.info().maxOldestUnsyncedMillis());
        closeAndCheck(3);
    }

    /** On a real stalled disk the write can hang too, and come back after T_stop. */
    @Test
    void aWriteThatReturnsAfterTStopIsNotAcknowledgedUntilTheDiskHasCaughtUp() throws Exception {
        start(PRODUCTION);
        stallAfterOneWrite();
        log.gate.hold(Kind.WRITE);
        submit(put(2, 100));
        await("the write hangs", () -> log.gate.heldCalls() == 2);
        log.advance(Duration.ofSeconds(10));
        log.gate.release(Kind.WRITE);
        await("the report waits, or 2 is acknowledged", () -> stage.isGateClosed() || committed() == 2);
        assertEquals(1, committed());
        log.release();
        recorder.awaitCommitted(2);
        closeAndCheck(2);
    }

    @Test
    void theAlertComesAtTWarnComesAgainAndEnds() throws Exception {
        start(PRODUCTION);
        stallAfterOneWrite();
        log.advance(Duration.ofMillis(999));
        assertFalse(log.info().stalled());
        log.advance(Duration.ofMillis(1));
        await("the alert", () -> log.info().stalled());
        await("its line", () -> log.warnings.size() == 1);
        String line = log.warnings.getFirst();
        assertTrue(line.contains("write that is not synced is 2000 ms old, " + size(put(1, 100)) + " acknowledged bytes are not synced")
                && line.contains("up to seq 0 is") && line.contains("From 10000 ms on, writes wait"), line);
        log.advance(Duration.ofMillis(9_999));
        submit(put(2, 100)); // 11,999 ms: no second line yet; the gate is closed
        await("the gate closes", () -> stage.isGateClosed());
        log.advance(Duration.ofMillis(1));
        await("the second line", () -> log.warnings.size() == 2);
        assertTrue(log.warnings.get(1).contains("is 12000 ms old"), log.warnings.get(1));
        log.advance(Duration.ofSeconds(2));
        log.release();
        await("the last line", () -> log.warnings.size() == 3);
        assertTrue(log.warnings.get(2).contains("has caught up; the longest wait was 14000 ms"), log.warnings.get(2));
        assertFalse(log.info().stalled());
        recorder.awaitCommitted(2);
        closeAndCheck(2);
        assertEquals(3, log.warnings.size(), log.warnings.toString());
    }

    @Test
    void underAlwaysASyncThatRunsForTWarnRaisesTheAlertToo() throws Exception {
        start(LogLimits.of(LogLevel.ALWAYS, LogOnTestDisk.NO_LIMIT));
        log.hold();
        submit(put(1, 100));
        log.awaitHeld();
        log.advance(Duration.ofSeconds(2));
        await("the alert", () -> log.warnings.size() == 1);
        assertTrue(log.warnings.getFirst().contains("waiting for 2000 ms") && log.warnings.getFirst().endsWith("Writes wait"),
                log.warnings.getFirst());
        LogInfo info = log.info();
        assertEquals(List.of(true, 0L, 0L, 0L), List.of(info.stalled(), info.unsyncedBytes(), info.oldestUnsyncedMillis(), info.durableSeq()));
        log.release();
        await("the last line", () -> log.warnings.size() == 2);
        recorder.awaitCommitted(1);
        assertEquals(1, log.info().durableSeq());
        closeAndCheck(1);
    }

    /** The sync thread and the log thread meet at every change of file; everything arrives, and U stays within B. */
    @Test
    void newFilesUnderLoadKeepTheLimit() throws Exception {
        log = LogOnTestDisk.create(SMALL_B);
        stage = (LogCommitStage) log.log.stage();
        stage.start(recorder);
        for (long seq = 1; seq <= 2_000; seq++) {
            submit(put(seq, 300));
        }
        recorder.awaitCommitted(2_000);
        assertTrue(log.info().maxUnsyncedBytes() <= B && log.info().logSegments() > 500, log.info().toString());
        closeAndCheck(2_000);
    }
}
