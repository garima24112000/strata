package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** {@link ImmediateCommitStage} meets the commit-stage contract. */
class ImmediateCommitStageTest extends CommitStageContract {
    private static final int ROUNDS = 20_000;

    @Override
    CommitStage newStage() {
        return new ImmediateCommitStage();
    }

    /**
     * Contract 5 at close: a record submitted just before close() is reported before close()
     * returns. The race is between the stage thread's read of the highest submitted seq and its
     * read of the closing flag, so this runs many short-lived stages.
     */
    @Test
    void closeReportsARecordSubmittedJustBeforeIt() {
        for (int round = 0; round < ROUNDS; round++) {
            ImmediateCommitStage stage = new ImmediateCommitStage();
            AtomicLong reported = new AtomicLong();
            stage.start(new CommitListener() {
                @Override
                public void committedThrough(long seq) {
                    reported.set(seq);
                }

                @Override
                public void failedFrom(long seq, Throwable cause) {
                    throw new AssertionError("no failure expected");
                }
            });
            stage.submit(new CommitRecord(1, 0, java.util.List.of(new Effect.Put(Cmd.key("k"), new byte[] {1}, Expiry.NONE)), 2));
            stage.close();
            assertEquals(1, reported.get(), "round " + round + ": the record submitted before close() is reported");
        }
    }
}
