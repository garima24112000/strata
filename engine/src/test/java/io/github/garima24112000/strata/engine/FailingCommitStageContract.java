package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Contract item 3 (ADR-003, section 8), for stages that can be made to fail. */
abstract class FailingCommitStageContract extends CommitStageContract {

    /** Commits through {@code seq} (everything up to it was submitted). */
    abstract void releaseThrough(CommitStage stage, long seq);

    /** Fails from the lowest seq not yet committed. */
    abstract void failNow(CommitStage stage);

    @Test
    void failureIsReportedOnceRightAfterTheLastCommitAndNothingFollows() throws Exception {
        CommitStage stage = newStage();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            hold(stage);
            Thread submitter = submitFrom(stage, recorder, 10);
            assertTrue(submitter.join(LIMIT));
            releaseThrough(stage, 4);
            failNow(stage);
            failNow(stage);
            releaseAll(stage);
            Thread more = submitFrom(stage, recorder, 0); // nothing; the stage must stay silent
            assertTrue(more.join(LIMIT));
            recorder.lock.lock();
            try {
                assertEquals(List.of("committed 4", "failed 5"), recorder.reports);
            } finally {
                recorder.lock.unlock();
            }
            assertEquals(List.of(), recorder.problems());
        } finally {
            stage.close();
        }
    }
}
