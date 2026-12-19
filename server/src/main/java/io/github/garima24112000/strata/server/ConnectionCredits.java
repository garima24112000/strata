package io.github.garima24112000.strata.server;

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * One connection's credits (ADR-002, section 4), under the connection's own lock: unanswered
 * commands and their request bytes (taken at admission, returned when the gate releases the
 * reply) and output bytes (counted when the reply's slot is filled, returned when its bytes are
 * written or discarded).
 *
 * <p>The reader waits here before it asks {@link Credits} for anything, and releases this lock
 * first: no thread holds both.
 *
 * <p>The event loop never waits here: {@link #tryAcquire} and {@link #checkEnd} look once, and when
 * the answer is "wait" they record, under the same lock and in the same step, that the loop waits.
 * Every change that could end the wait clears that record under the lock and, after unlocking,
 * calls the listener, which signals the loop (ADR-001, section 4). Recording the wait after
 * unlocking would let a change fall in between, see no waiter, and signal nobody.
 */
public final class ConnectionCredits {
    /** Why {@link #acquire} returned. */
    public enum Admission {
        ADMITTED,
        /** The connection closed (or the server is shutting down) while the reader waited. */
        CLOSED,
        /** Reading was stopped by the output limit and the socket accepted no reply bytes for the stall time. */
        STALLED,
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final int maxCommands;
    private final long maxRequestBytes;
    private final long outputLimit;
    private final long stallNanos;
    private final LongSupplier clock;
    /** Signals the event loop; called after unlocking, never under the lock. May be null. */
    private final Runnable listener;
    /** Points where tests run another thread's step; {@link Interleaving#NONE} in production. */
    Interleaving interleaving = Interleaving.NONE;

    // Guarded by lock.
    private long commands;
    private long requestBytes;
    private long output;
    private volatile boolean closed;
    /** Last time the socket accepted reply bytes (nanos). */
    private volatile long lastOutputProgress;
    /** While the writer is in a socket write: when that write began (nanos); otherwise -1. */
    private volatile long writingSince = -1;
    /** While the reader waits on the output limit: when that wait began; otherwise -1. */
    private long stoppedByOutputSince = -1;
    /** The event loop looked, was told to wait, and has not been signalled since. Guarded by lock. */
    private boolean loopWaiting;

    public ConnectionCredits(int maxCommands, long maxRequestBytes, long outputLimit, Duration stallTime) {
        this(maxCommands, maxRequestBytes, outputLimit, stallTime, System::nanoTime, null);
    }

    /**
     * With a listener that signals the event loop when a wait it recorded may be over. A factory,
     * not a constructor: a method reference that returns a number would otherwise match the clock
     * constructor's {@code LongSupplier} as well as a {@code Runnable}.
     */
    public static ConnectionCredits withListener(int maxCommands, long maxRequestBytes, long outputLimit, Duration stallTime,
            Runnable listener) {
        return new ConnectionCredits(maxCommands, maxRequestBytes, outputLimit, stallTime, System::nanoTime, listener);
    }

    ConnectionCredits(int maxCommands, long maxRequestBytes, long outputLimit, Duration stallTime, LongSupplier clock) {
        this(maxCommands, maxRequestBytes, outputLimit, stallTime, clock, null);
    }

    ConnectionCredits(int maxCommands, long maxRequestBytes, long outputLimit, Duration stallTime, LongSupplier clock,
            Runnable listener) {
        this.listener = listener;
        this.maxCommands = maxCommands;
        this.maxRequestBytes = maxRequestBytes;
        this.outputLimit = outputLimit;
        this.stallNanos = stallTime.toNanos();
        this.clock = clock;
        this.lastOutputProgress = clock.getAsLong();
    }

    /** A snapshot, for checks and the stall log. */
    public record Snapshot(long commands, long requestBytes, long output, boolean closed) {
    }

    public Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(commands, requestBytes, output, closed);
        } finally {
            lock.unlock();
        }
    }

    /** Whether a reader waits in {@link #acquire} (tests). */
    boolean hasWaiter() {
        lock.lock();
        try {
            return lock.hasWaiters(changed);
        } finally {
            lock.unlock();
        }
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Takes one command and its request bytes, waiting while the connection is at its count,
     * request-byte or output limit. A command is always admitted when nothing is unanswered, however
     * large its request (ADR-002, section 4). While the output limit stops it, the stall rule applies.
     */
    public Admission acquire(long bytes) throws InterruptedException {
        return await(bytes, true);
    }

    /**
     * After the client ended its input: waits until the connection closes (the writer closes it
     * once every reply is written), applying the stall rule meanwhile. Returns CLOSED or STALLED.
     */
    public Admission awaitEnd() throws InterruptedException {
        return await(0, false);
    }

    /**
     * The event loop's admission: one look, never waiting. Returns {@link #LOOK_ADMITTED},
     * {@link #LOOK_CLOSED}, {@link #LOOK_STALLED}, or a wait: {@link #WAIT_UNTIMED} or the
     * nanoseconds left until the stall rule fires. A wait is recorded under the lock, so the next
     * change calls the listener.
     */
    public long tryAcquire(long bytes) {
        return look(bytes, true);
    }

    /**
     * The event loop, after the client ended its input: as {@link #awaitEnd}, one look. Returns
     * {@link #LOOK_CLOSED}, {@link #LOOK_STALLED} or a wait, recorded as for {@link #tryAcquire}.
     */
    public long checkEnd() {
        return look(0, false);
    }

    private long look(long bytes, boolean admit) {
        interleaving.at("look:before");
        long look;
        lock.lock();
        try {
            look = lookLocked(bytes, admit);
            if (look >= 0) {
                loopWaiting = true; // in the same step as the failed check (ADR-001, section 4)
            }
        } finally {
            lock.unlock();
        }
        interleaving.at("look:unlocked");
        return look;
    }

    /** Takes the event loop's recorded wait, if any: true if the listener must be called after unlocking. */
    private boolean takeLoopWaiterLocked() {
        if (!loopWaiting) {
            return false;
        }
        loopWaiting = false;
        return listener != null;
    }

    private void signalLoop(boolean signal) {
        if (signal) {
            listener.run();
        }
    }

    private Admission await(long bytes, boolean admit) throws InterruptedException {
        lock.lock();
        try {
            while (true) {
                long look = lookLocked(bytes, admit);
                if (look == LOOK_ADMITTED) {
                    return Admission.ADMITTED;
                } else if (look == LOOK_CLOSED) {
                    return Admission.CLOSED;
                } else if (look == LOOK_STALLED) {
                    return Admission.STALLED;
                } else if (look == WAIT_UNTIMED) {
                    changed.await();
                } else {
                    changed.awaitNanos(look);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** {@link #lookLocked}: the command was admitted. */
    static final long LOOK_ADMITTED = -1;
    /** {@link #lookLocked}: the connection is closed. */
    static final long LOOK_CLOSED = -2;
    /** {@link #lookLocked}: the stall rule fired. */
    static final long LOOK_STALLED = -3;
    /** {@link #lookLocked}: wait for a change; no stall timer runs. */
    static final long WAIT_UNTIMED = Long.MAX_VALUE;

    /**
     * One look at the connection's credit, under the lock: admits the command if it fits (when
     * {@code admit}), else keeps the stall rule's bookkeeping. Returns one of the {@code LOOK_}
     * values, {@link #WAIT_UNTIMED}, or the nanoseconds left until the stall rule fires. Shared by
     * the blocking {@link #acquire} and the event loop's non-blocking path, so both apply the same
     * limits and the same stall rule (ADR-001, section 2).
     */
    private long lookLocked(long bytes, boolean admit) {
        if (closed) {
            return LOOK_CLOSED;
        }
        boolean outputFits = output < outputLimit;
        if (admit) {
            boolean countFits = commands < maxCommands;
            boolean bytesFit = commands == 0 || requestBytes + bytes <= maxRequestBytes;
            if (countFits && bytesFit && outputFits) {
                stoppedByOutputSince = -1;
                commands++;
                requestBytes += bytes;
                return LOOK_ADMITTED;
            }
        }
        if (!outputFits) {
            long now = clock.getAsLong();
            if (stoppedByOutputSince < 0) {
                stoppedByOutputSince = now;
            }
            // The timer runs only while released reply bytes wait on the socket. Replies
            // held by the gate for a commit are not the client's doing (journal, step 2.4).
            long writing = writingSince;
            if (writing >= 0) {
                long since = Math.max(Math.max(stoppedByOutputSince, writing), lastOutputProgress);
                long left = since + stallNanos - now;
                if (left <= 0) {
                    return LOOK_STALLED;
                }
                return left;
            }
        } else {
            stoppedByOutputSince = -1;
        }
        return WAIT_UNTIMED;
    }

    /**
     * The protocol-error command: admitted even at the limits, because it is the connection's last
     * command, but counted like any other (ADR-002, section 6).
     */
    public void acquireAlways(long bytes) {
        lock.lock();
        try {
            commands++;
            requestBytes += bytes;
        } finally {
            lock.unlock();
        }
    }

    /** The gate released a reply: its command and request bytes come back. */
    public void releaseCommand(long count, long bytes) {
        if (count == 0 && bytes == 0) {
            return;
        }
        boolean signal;
        lock.lock();
        try {
            if (count < 0 || bytes < 0 || count > commands || bytes > requestBytes) {
                throw new CreditViolation("returned " + count + " commands and " + bytes + " request bytes, but "
                        + commands + " and " + requestBytes + " are in use");
            }
            commands -= count;
            requestBytes -= bytes;
            changed.signalAll();
            signal = takeLoopWaiterLocked();
        } finally {
            lock.unlock();
        }
        signalLoop(signal);
    }

    /** A reply's slot was filled: its output bytes count from now. */
    public void addOutput(long bytes) {
        boolean signal = false;
        lock.lock();
        try {
            boolean crossed = output < outputLimit && output + bytes >= outputLimit;
            output += bytes;
            if (crossed) {
                changed.signalAll(); // a waiting reader starts applying the stall rule
                signal = takeLoopWaiterLocked();
            }
        } finally {
            lock.unlock();
        }
        signalLoop(signal);
    }

    /** A reply's bytes were written (or discarded): its output bytes come back. */
    public void releaseOutput(long bytes) {
        if (bytes == 0) {
            return;
        }
        boolean signal;
        lock.lock();
        try {
            if (bytes < 0 || bytes > output) {
                throw new CreditViolation("returned " + bytes + " output bytes, but " + output + " are in use");
            }
            output -= bytes;
            changed.signalAll();
            signal = takeLoopWaiterLocked();
        } finally {
            lock.unlock();
        }
        signalLoop(signal);
    }

    /** The writer starts a socket write of released reply bytes: the stall timer may run. */
    public void writeStarted() {
        boolean signal;
        lock.lock();
        try {
            writingSince = clock.getAsLong();
            changed.signalAll();
            signal = takeLoopWaiterLocked();
        } finally {
            lock.unlock();
        }
        signalLoop(signal);
    }

    /** The write finished (or failed): nothing released waits on the socket. */
    public void writeEnded() {
        writingSince = -1;
    }

    /** The socket accepted reply bytes: the stall timer restarts. */
    public void outputProgress() {
        lastOutputProgress = clock.getAsLong();
    }

    /** The connection closed: a waiting reader gives up. */
    public void close() {
        boolean signal;
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
            signal = takeLoopWaiterLocked();
        } finally {
            lock.unlock();
        }
        signalLoop(signal);
    }
}
