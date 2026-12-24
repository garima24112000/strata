package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.CommitStageContract.Recorder;
import io.github.garima24112000.strata.storage.FailingDisk;
import io.github.garima24112000.strata.storage.FailingDisk.Fault;
import io.github.garima24112000.strata.storage.ForgetfulDisk;
import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The log's failures (ADR-004, section 7): the first one is final, and it is reported from the batch's first seq. */
class LogFailureTest {
    private static CommitRecord put(long seq) {
        return new CommitRecord(seq, seq, List.of(new Effect.Put(Cmd.key("k" + seq), new byte[300], Expiry.NONE)), 1);
    }

    /** Planted W2. On Linux a second sync after a failed one can report success for data that is lost. */
    @Test
    void aFailedSyncIsNeverRetried() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(10);
        log.log.stage().start(recorder);
        log.log.stage().submit(put(1));
        recorder.awaitCommitted(1);
        log.gate.failNext(Kind.FORCE);
        int before = log.gate.calls();
        log.log.stage().submit(put(2));
        log.log.stage().close();
        assertEquals(List.of("committed 1", "failed 2"), recorder.reports);
        assertEquals(before + 2, log.gate.calls(), "one write, one sync, and nothing after it");
        assertTrue(log.warnings.getFirst().contains("failed at seq 2; no writes are accepted until a restart"), log.warnings.toString());
    }

    /** Whatever call fails, for whatever batches: one report, right after the last commit; nothing more touches the disk. */
    @Test
    void theFirstFailureOfAnyCallIsFinal() throws Exception {
        int firstStart = 4; // create, write the header, sync the file, sync the directory
        int failures = 0;
        for (int call = firstStart + 1; call <= 40; call++) {
            int failAt = call;
            LogOnTestDisk log = new LogOnTestDisk(new ForgetfulDisk(), LogOnTestDisk.SMALL, LogOnTestDisk.NO_LIMIT,
                    below -> new FailingDisk(below, failAt, Fault.ERROR));
            Recorder recorder = new Recorder();
            log.log.stage().start(recorder);
            for (long seq = 1; seq <= 12; seq++) {
                recorder.highestSubmitted.set(seq);
                log.log.stage().submit(put(seq)); // also after the failure: it is ignored
            }
            log.log.stage().close();
            assertEquals(List.of(), recorder.problems(), "call " + call);
            if (recorder.failedFrom == 0) {
                assertEquals(12, recorder.lastCommitted, "call " + call);
                continue;
            }
            failures++;
            assertEquals(failAt - 1, log.gate.calls(), "the failed call was the last one");
            assertEquals(1, log.warnings.size(), log.warnings.toString());
            for (boolean powerFailure : List.of(false, true)) {
                long kept = log.restart(powerFailure).log.state().lastSeq();
                assertTrue(kept >= recorder.lastCommitted, "call " + call + ": " + kept + " kept, " + recorder.reports);
            }
        }
        assertTrue(failures > 10, "failures seen: " + failures);
    }

    /** Through the executor: what a client is told, and what a restart may bring back (ADR-003, sections 6 and 7). */
    @Test
    void aFailedWriteIsUncertainAndMayComeBackAfterTheRestart() throws Exception {
        for (Kind kind : List.of(Kind.WRITE, Kind.FORCE)) {
            LogOnTestDisk log = LogOnTestDisk.create();
            List<Result> after = new ArrayList<>();
            try (Harness h = new Harness(log.log.stage())) {
                Client c = h.client();
                c.send(set("k", "v1"));
                c.awaitReplies(1, Harness.LIMIT);
                log.gate.failNext(kind);
                c.send(set("k", "v2"));
                c.awaitReplies(2, Harness.LIMIT);
                c.send(get("k"), set("k", "v3"));
                c.awaitReplies(4, Harness.LIMIT);
                assertEquals(List.of(Result.OK, Cmd.uncertainWrite(2), bulk("v1"), Cmd.readOnly(2)), c.results(), kind.toString());
                assertEquals(List.of(), h.fatals);
                after.addAll(List.of(bulk("v1"), bulk("v2")));
            }
            LogOnTestDisk next = log.restart(false);
            String kept = Cmd.text(next.log.state().store().find(Cmd.key("k")).value());
            assertEquals(kind == Kind.WRITE ? "v1" : "v2", kept, "written and not synced: it comes back");
            assertTrue(after.contains(bulk(kept)));
            // And the next server goes on.
            LogKit.append(next, List.of(new CommitRecord(next.log.state().lastSeq() + 1, Harness.START,
                    List.of(new Effect.Delete(Cmd.key("k"))), 1)));
            assertEquals(0, next.restart(true).log.state().store().size());
        }
    }

    // ---- the level everysec

    private static void await(String what, java.util.function.BooleanSupplier condition) {
        long end = System.nanoTime() + Harness.LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timed out waiting for: " + what);
            Thread.onSpinWait();
        }
    }

    /** Planted W15. The writes that were already acknowledged stay readable, and the server says that they may be lost. */
    @Test
    void aFailedSyncUnderEverysecStopsTheNode() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC);
        try (Harness h = new Harness(log.log.stage())) {
            Client c = h.client();
            c.send(set("a", "1"), set("b", "2"));
            c.awaitReplies(2, Harness.LIMIT);
            log.failNextSync();
            int before = log.gate.calls();
            log.advance(Duration.ofSeconds(1));
            await("the sync fails", () -> log.gate.calls() == before + 1);
            await("the executor hears of it, or the log says that it goes on", () -> h.failurePoint() != 0 || log.info().durableSeq() != 0
                    || log.gate.calls() > before + 1 || log.warnings.stream().anyMatch(line -> !line.contains("no writes are accepted")));
            assertEquals(3, h.failurePoint(), log.warnings.toString());
            c.send(set("c", "3"), get("a"), get("b"));
            c.awaitReplies(5, Harness.LIMIT);
            assertEquals(List.of(Result.OK, Result.OK, Cmd.readOnly(3), bulk("1"), bulk("2")), c.results());
            await("both lines", () -> log.warnings.size() == 2);
            assertTrue(log.warnings.get(0).contains("syncing the log failed at seq 3; no writes are accepted until a restart"), log.warnings.toString());
            assertTrue(log.warnings.get(1).contains("from seq 1 to 2 are not known to be on the disk"), log.warnings.toString());
            assertEquals(0, log.info().durableSeq());
            assertEquals(before + 1, log.gate.calls(), "nothing touches the disk after the failed sync");
            assertEquals(List.of(), h.fatals);
        }
        assertEquals(2, log.restart(false).log.state().lastSeq());
        assertEquals(0, log.restart(true).log.state().lastSeq(), "the worst case the second line warns of");
    }

    /** ADR-004, section 7: what was acknowledged before a failed write gets one ordinary sync. */
    @Test
    void afterAFailedWriteUnderEverysecTheAcknowledgedOnesAreSynced() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC);
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(2);
        log.log.stage().start(recorder);
        log.log.stage().submit(put(1));
        recorder.awaitCommitted(1);
        log.failNextWrite();
        int before = log.gate.calls();
        log.log.stage().submit(put(2));
        await("both lines", () -> log.warnings.size() == 2);
        assertEquals(List.of("committed 1", "failed 2"), recorder.reports);
        assertTrue(log.warnings.get(1).contains("everything acknowledged before the failure is synced"), log.warnings.toString());
        assertEquals(before + 2, log.gate.calls(), "the write, and one sync");
        assertEquals(1, log.info().durableSeq());
        log.log.stage().close();
        assertEquals(1, log.restart(true).log.state().lastSeq());
    }

    /** A sync fails while a write runs. Whichever takes the lock second sees the first: the write is never reported. */
    @Test
    void aWriteThatEndsAfterASyncFailedIsNotReported() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC);
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(3);
        log.log.stage().start(recorder);
        log.log.stage().submit(put(1));
        recorder.awaitCommitted(1);
        log.hold();
        log.advance(Duration.ofSeconds(1));
        log.awaitHeld();
        log.holdWrites();
        log.log.stage().submit(put(2));
        await("the write hangs too", () -> log.gate.heldCalls() == 2);
        log.failNextSync();
        log.gate.release(Kind.FORCE);
        await("the failure", () -> !log.warnings.isEmpty());
        log.log.stage().submit(put(3));
        log.release();
        log.log.stage().close();
        assertEquals(List.of("committed 1", "failed 2"), recorder.reports);
        assertEquals(List.of(), recorder.problems());
    }

    /** As {@link #theFirstFailureOfAnyCallIsFinal}, with syncs on a second thread all the time. */
    @Test
    void theFirstFailureOfAnyCallIsFinalUnderEverysec() throws Exception {
        int failures = 0;
        for (int call = 5; call <= 60; call++) {
            int failAt = call;
            LogOnTestDisk log = new LogOnTestDisk(new ForgetfulDisk(), LogOnTestDisk.SMALL,
                    LogLimits.of(LogLevel.EVERYSEC, LogOnTestDisk.NO_LIMIT).withMaxUnsyncedBytes(700),
                    below -> new FailingDisk(below, failAt, Fault.ERROR));
            Recorder recorder = new Recorder();
            log.log.stage().start(recorder);
            for (long seq = 1; seq <= 20; seq++) {
                recorder.highestSubmitted.set(seq);
                log.log.stage().submit(put(seq));
            }
            log.log.stage().close();
            assertEquals(List.of(), recorder.problems(), "call " + call);
            if (recorder.failedFrom == 0) {
                assertEquals(20, recorder.lastCommitted, "call " + call);
                continue;
            }
            failures++;
            assertEquals(recorder.lastCommitted + 1, recorder.failedFrom);
            // At most the other thread's call that was running, and the one sync that section 7 allows.
            assertTrue(log.gate.calls() <= failAt - 1 + 2, "call " + call + ": " + log.gate.calls());
            assertEquals(2, log.warnings.size(), log.warnings.toString());
            assertTrue(log.warnings.getFirst().contains("injected: call " + failAt + " failed"), "whichever thread reports it, with "
                    + "the disk's reason: " + log.warnings);
            long durable = log.info().durableSeq();
            assertTrue(log.restart(false).log.state().lastSeq() >= recorder.lastCommitted, "call " + call);
            assertTrue(log.restart(true).log.state().lastSeq() >= durable, "call " + call);
            if (log.warnings.get(1).contains("is synced")) {
                assertTrue(durable >= recorder.lastCommitted, "call " + call);
            }
        }
        assertTrue(failures > 20, "failures seen: " + failures);
    }
}
