package io.github.garima24112000.strata.engine;

/** {@link ImmediateCommitStage} meets the commit-stage contract. */
class ImmediateCommitStageTest extends CommitStageContract {
    @Override
    CommitStage newStage() {
        return new ImmediateCommitStage();
    }
}
