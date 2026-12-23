package io.github.garima24112000.strata.engine;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A commit stage that tests and the manual test server control by hand (ADR-003, section 8). It
 * persists nothing. It lives in engine's test fixtures and is never on a production classpath.
 *
 * <p>Modes: running (the default) commits each batch as it arrives, after an optional delay;
 * paused holds every record until released. Controls ({@link #pause}, {@link #resume}, {@link
 * #releaseThrough}, {@link #failAt}, {@link #failNow}) report to the listener on the calling thread
 * before they return, so a test that then calls the executor's {@code call} sees their effect.
 * Automatic commits are reported on the stage's own thread, because {@link #submit} must not call
 * the listener on the executor's thread. Every report is made under the stage's lock, so reports
 * keep one order whichever thread makes them.
 */
public final class ControllableCommitStage implements CommitStage {
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(10);

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Thread thread = Thread.ofPlatform().name("strata-controllable-commit").daemon(true).unstarted(this::run);

    // Guarded by lock.
    private CommitListener listener;
    private final List<Long> submittedSeqs = new ArrayList<>();
    /**
     * The most recent records themselves (at most {@link #RECORDS_KEPT}), for tests that check their
     * times and effects (ADR-009). Bounded, so a long test does not keep every value alive.
     */
    private final java.util.ArrayDeque<CommitRecord> submittedRecords = new java.util.ArrayDeque<>();
    public static final int RECORDS_KEPT = 10_000;
    private long highestSubmitted;
    private long reported;
    private long failedFrom;
    private long failAt;
    private long releaseTarget;
    private boolean paused;
    private boolean closed;
    private Duration delay = Duration.ZERO;

    private ControllableCommitStage(boolean paused) {
        this.paused = paused;
    }

    /** A stage that commits each batch as it arrives. */
    public static ControllableCommitStage running() {
        return new ControllableCommitStage(false);
    }

    /** A stage that holds every record until released. */
    public static ControllableCommitStage paused() {
        return new ControllableCommitStage(true);
    }

    /**
     * A paused stage for an executor that starts after {@code lastSeq} ({@link StartState}): it
     * expects {@code lastSeq + 1} first and counts everything up to {@code lastSeq} as committed.
     */
    public static ControllableCommitStage pausedAfter(long lastSeq) {
        ControllableCommitStage stage = new ControllableCommitStage(true);
        stage.highestSubmitted = lastSeq;
        stage.reported = lastSeq;
        stage.releaseTarget = lastSeq;
        return stage;
    }

    @Override
    public void start(CommitListener listener) {
        lock.lock();
        try {
            if (this.listener != null) {
                throw new IllegalStateException("already started");
            }
            this.listener = listener;
        } finally {
            lock.unlock();
        }
        thread.start();
    }

    @Override
    public void submit(CommitRecord record) {
        lock.lock();
        try {
            if (record.seq() != highestSubmitted + 1) {
                throw new IllegalArgumentException("record seq " + record.seq() + " submitted; expected " + (highestSubmitted + 1));
            }
            highestSubmitted = record.seq();
            submittedSeqs.add(record.seq());
            submittedRecords.addLast(record);
            if (submittedRecords.size() > RECORDS_KEPT) {
                submittedRecords.removeFirst();
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    // ---- controls

    /** Holds every record not yet committed until it is released. */
    public void pause() {
        lock.lock();
        try {
            paused = true;
            releaseTarget = reported;
        } finally {
            lock.unlock();
        }
    }

    /** Goes back to committing each batch as it arrives; commits everything submitted now. */
    public void resume() {
        lock.lock();
        try {
            paused = false;
            reportUpTo(target());
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Commits every submitted record up to {@code seq}. Records up to {@code seq} that are not yet
     * submitted are committed when they arrive (on the stage's thread).
     */
    public void releaseThrough(long seq) {
        lock.lock();
        try {
            releaseTarget = Math.max(releaseTarget, seq);
            reportUpTo(target());
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Commits every record submitted so far. */
    public void releaseAll() {
        lock.lock();
        try {
            releaseThrough(highestSubmitted);
        } finally {
            lock.unlock();
        }
    }

    /** In running mode, waits this long before reporting each batch. */
    public void delay(Duration delay) {
        lock.lock();
        try {
            this.delay = delay;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * When commits reach {@code seq}, reports "committed through seq - 1", then "failed from seq".
     * Takes effect at once if {@code seq} is already released.
     */
    public void failAt(long seq) {
        lock.lock();
        try {
            if (failedFrom != 0) {
                throw new IllegalStateException("already failed from " + failedFrom);
            }
            if (seq <= reported) {
                throw new IllegalArgumentException("seq " + seq + " is already committed (through " + reported + ")");
            }
            failAt = seq;
            reportUpTo(target());
        } finally {
            lock.unlock();
        }
    }

    /** Fails from the lowest seq not yet committed. Does nothing if the stage has already failed. */
    public void failNow() {
        lock.lock();
        try {
            if (failedFrom == 0) {
                fail(reported + 1);
            }
        } finally {
            lock.unlock();
        }
    }

    // ---- inspection, for tests and the console

    /** Waits until a record with at least this seq has been submitted; false on timeout. */
    public boolean awaitSubmitted(long seq, Duration timeout) throws InterruptedException {
        return awaitState(() -> highestSubmitted >= seq, timeout);
    }

    /** Waits until commits are reported through at least this seq; false on timeout. */
    public boolean awaitReported(long seq, Duration timeout) throws InterruptedException {
        return awaitState(() -> reported >= seq, timeout);
    }

    /** The highest seq submitted. */
    public long highestSubmitted() {
        return locked(() -> highestSubmitted);
    }

    /** The highest seq reported committed. */
    public long highestReported() {
        return locked(() -> reported);
    }

    /** The seq the stage failed from, or 0. */
    public long failedFrom() {
        return locked(() -> failedFrom);
    }

    /** Every seq submitted, in order. */
    public List<Long> submittedSeqs() {
        return locked(() -> List.copyOf(submittedSeqs));
    }

    /** The most recent records submitted (at most {@link #RECORDS_KEPT}), in order. */
    public List<CommitRecord> submittedRecords() {
        return locked(() -> List.copyOf(submittedRecords));
    }

    /** Whether the stage is paused. */
    public boolean isPaused() {
        return locked(() -> paused);
    }

    /** One line for the console: mode, submitted, reported, failure. */
    public String status() {
        return locked(() -> (paused ? "paused" : "running") + (delay.isZero() ? "" : " (delay " + delay.toMillis() + " ms)")
                + "; submitted through " + highestSubmitted + "; committed through " + reported
                + (failedFrom != 0 ? "; failed from " + failedFrom : failAt != 0 ? "; will fail at " + failAt : ""));
    }

    /**
     * Stops the stage. Records not yet committed are failed (a paused stage would otherwise leave
     * them unreported, against the contract).
     */
    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            if (failedFrom == 0 && reported < highestSubmitted && paused) {
                fail(reported + 1);
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (thread.isAlive()) {
            try {
                if (!thread.join(CLOSE_LIMIT)) {
                    throw new IllegalStateException("stage thread did not stop within " + CLOSE_LIMIT);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while closing the stage", e);
            }
        }
    }

    // ---- internals; lock held

    private long target() {
        if (failedFrom != 0) {
            return reported;
        }
        return paused ? Math.min(releaseTarget, highestSubmitted) : highestSubmitted;
    }

    private void reportUpTo(long target) {
        if (failedFrom != 0 || listener == null) {
            return;
        }
        if (failAt != 0 && failAt <= target) {
            if (failAt - 1 > reported) {
                reported = failAt - 1;
                listener.committedThrough(reported);
            }
            fail(failAt);
            return;
        }
        if (target > reported) {
            reported = target;
            listener.committedThrough(target);
            changed.signalAll();
        }
    }

    private void fail(long seq) {
        failedFrom = seq;
        listener.failedFrom(seq, new IOException("injected commit failure at seq " + seq));
        changed.signalAll();
    }

    private void run() {
        lock.lock();
        try {
            while (true) {
                if (failedFrom == 0 && target() > reported) {
                    if (!paused && !delay.isZero()) {
                        long remaining = delay.toNanos();
                        while (remaining > 0 && !closed) {
                            remaining = changed.awaitNanos(remaining);
                        }
                    }
                    reportUpTo(target());
                } else if (closed) {
                    return;
                } else {
                    changed.await();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    private boolean awaitState(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while (!condition.getAsBoolean()) {
                if (remaining <= 0) {
                    return false;
                }
                remaining = changed.awaitNanos(remaining);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private <T> T locked(java.util.function.Supplier<T> read) {
        lock.lock();
        try {
            return read.get();
        } finally {
            lock.unlock();
        }
    }
}
