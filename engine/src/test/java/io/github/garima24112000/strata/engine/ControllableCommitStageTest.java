package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link ControllableCommitStage} meets the contract, and its controls do what they say. */
class ControllableCommitStageTest extends FailingCommitStageContract {
    @Override
    CommitStage newStage() {
        return ControllableCommitStage.running();
    }

    @Override
    void hold(CommitStage stage) {
        ((ControllableCommitStage) stage).pause();
    }

    @Override
    void releaseAll(CommitStage stage) {
        ((ControllableCommitStage) stage).resume();
    }

    @Override
    void releaseThrough(CommitStage stage, long seq) {
        ((ControllableCommitStage) stage).releaseThrough(seq);
    }

    @Override
    void failNow(CommitStage stage) {
        ((ControllableCommitStage) stage).failNow();
    }

    @Test
    void releaseThroughASeqNotYetSubmittedCommitsItWhenItArrives() throws Exception {
        ControllableCommitStage stage = ControllableCommitStage.paused();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            stage.releaseThrough(3);
            Thread submitter = submitFrom(stage, recorder, 5);
            assertTrue(submitter.join(LIMIT));
            recorder.awaitCommitted(3);
            assertEquals(3, stage.highestReported(), "4 and 5 stay held");
            assertEquals(List.of(), recorder.problems());
        } finally {
            stage.close();
        }
    }

    @Test
    void failAtFailsWhenCommitsReachTheSeq() throws Exception {
        ControllableCommitStage stage = ControllableCommitStage.paused();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            Thread submitter = submitFrom(stage, recorder, 8);
            assertTrue(submitter.join(LIMIT));
            stage.failAt(6);
            stage.releaseThrough(4);
            stage.releaseAll();
            recorder.lock.lock();
            try {
                assertEquals(List.of("committed 4", "committed 5", "failed 6"), recorder.reports);
            } finally {
                recorder.lock.unlock();
            }
            assertEquals(6, stage.failedFrom());
            assertEquals(List.of(), recorder.problems());
        } finally {
            stage.close();
        }
    }

    @Test
    void delayHoldsEachBatchInRunningMode() throws Exception {
        ControllableCommitStage stage = ControllableCommitStage.running();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            stage.delay(Duration.ofMillis(200));
            long start = System.nanoTime();
            Thread submitter = submitFrom(stage, recorder, 1);
            assertTrue(submitter.join(LIMIT));
            recorder.awaitCommitted(1);
            long took = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertTrue(took >= 200, "reported after " + took + " ms; the delay is 200 ms");
        } finally {
            stage.close();
        }
    }
}
