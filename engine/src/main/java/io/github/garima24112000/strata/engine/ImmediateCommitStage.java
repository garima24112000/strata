package io.github.garima24112000.strata.engine;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The production commit stage of Sections 2 to 5: every submitted record is reported committed as
 * soon as the stage's thread wakes. It persists nothing, so a restart loses all data. Section 6
 * replaces it with the WAL.
 */
public final class ImmediateCommitStage implements CommitStage {
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(10);

    private final AtomicLong highestSubmitted = new AtomicLong();
    private final Thread thread = Thread.ofPlatform().name("strata-commit").daemon(true).unstarted(this::run);
    private volatile CommitListener listener;
    private volatile boolean closing;

    @Override
    public void start(CommitListener listener) {
        if (this.listener != null) {
            throw new IllegalStateException("already started");
        }
        this.listener = listener;
        thread.start();
    }

    @Override
    public void submit(CommitRecord record) {
        long expected = highestSubmitted.get() + 1;
        if (record.seq() != expected) {
            throw new IllegalArgumentException("record seq " + record.seq() + " submitted; expected " + expected);
        }
        highestSubmitted.set(record.seq());
        LockSupport.unpark(thread);
    }

    private void run() {
        long reported = 0;
        while (true) {
            // Read the flag before the seq: close() comes after the last submit, so once the flag
            // is seen, every submitted seq is visible too (journal, step 2.3).
            boolean closingSeen = closing;
            long submitted = highestSubmitted.get();
            if (submitted > reported) {
                listener.committedThrough(submitted);
                reported = submitted;
            } else if (closingSeen) {
                return;
            } else {
                LockSupport.park(this);
            }
        }
    }

    @Override
    public void close() {
        closing = true;
        LockSupport.unpark(thread);
        if (thread.isAlive()) {
            try {
                if (!thread.join(CLOSE_LIMIT)) {
                    throw new IllegalStateException("commit thread did not stop within " + CLOSE_LIMIT);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while closing the commit stage", e);
            }
        }
    }
}
