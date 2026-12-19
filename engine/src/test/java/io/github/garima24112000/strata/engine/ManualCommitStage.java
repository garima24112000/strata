package io.github.garima24112000.strata.engine;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A commit stage that only records what it is given; the test calls the listener itself, to send
 * reports a correct stage never would (out of order, after a failure) or to send them while the
 * executor is busy.
 */
final class ManualCommitStage implements CommitStage {
    volatile CommitListener listener;
    final List<Long> submitted = new CopyOnWriteArrayList<>();

    @Override
    public void start(CommitListener listener) {
        this.listener = listener;
    }

    @Override
    public void submit(CommitRecord record) {
        submitted.add(record.seq());
    }

    @Override
    public void close() {
    }
}
