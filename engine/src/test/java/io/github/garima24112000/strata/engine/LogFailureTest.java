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
}
