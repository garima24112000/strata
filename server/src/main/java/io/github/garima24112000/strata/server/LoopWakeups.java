package io.github.garima24112000.strata.server;

import java.io.IOException;
import java.nio.channels.Selector;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * How other threads tell the event loop about work, and the loop's only way to sleep (ADR-001,
 * section 3).
 *
 * <p>A producer records its work first (a connection added to the ready queue, at most once while
 * its {@code queued} flag is set; or a task added), then sets {@code wakeupPending} and, if it was
 * clear, wakes the selector. The loop, after every select, clears {@code wakeupPending} and only
 * then drains both queues, clearing each connection's flag as it takes it. So a producer that
 * records after the clear wakes the next select, and one that records before the clear is seen by
 * the drain. The selector's wakeup is consumed only by a select, so no lock wait or other park of
 * the loop thread can lose it, which is how the writer and the executor lost theirs (journal,
 * steps 2.3 and 2.4).
 */
final class LoopWakeups {
    /** What the loop serves: a connection with a flag that says it is in the ready queue. */
    interface Ready {
        AtomicBoolean queued();
    }

    /** The loop's sleep: a selector in production, a fake in tests. */
    interface Sleeper {
        /** Waits for readiness or a wakeup: {@code millis} &lt; 0 without a timeout, 0 not at all. */
        void select(long millis) throws IOException;

        void wakeup();
    }

    /** No stall deadline: the loop may sleep until woken. */
    static final long NO_DEADLINE = Long.MAX_VALUE;

    private final Sleeper sleeper;
    private final AtomicBoolean wakeupPending = new AtomicBoolean();
    private final ConcurrentLinkedQueue<Ready> ready = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    /** Points where tests run a producer's step; {@link Interleaving#NONE} in production. */
    Interleaving interleaving = Interleaving.NONE;

    LoopWakeups(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    static Sleeper of(Selector selector) {
        return new Sleeper() {
            @Override
            public void select(long millis) throws IOException {
                if (millis < 0) {
                    selector.select();
                } else if (millis == 0) {
                    selector.selectNow();
                } else {
                    selector.select(millis);
                }
            }

            @Override
            public void wakeup() {
                selector.wakeup();
            }
        };
    }

    // ---- producers: any thread, never waiting

    /** The connection has work: serve it in the loop's next turn. */
    void signal(Ready r) {
        if (enqueue(r)) {
            requestWakeup();
        }
    }

    /** Runs {@code task} on the loop thread in its next turn. */
    void post(Runnable task) {
        enqueueTask(task);
        requestWakeup();
    }

    /** First half of {@link #post}. */
    void enqueueTask(Runnable task) {
        tasks.add(task);
    }

    /** First half of {@link #signal}: false if the connection is already queued (its producer wakes the loop). */
    boolean enqueue(Ready r) {
        if (!r.queued().compareAndSet(false, true)) {
            return false;
        }
        ready.add(r);
        return true;
    }

    /** Second half of {@link #signal} and {@link #post}. */
    void requestWakeup() {
        if (wakeupPending.compareAndSet(false, true)) {
            sleeper.wakeup();
        }
    }

    // ---- the loop thread

    /**
     * One turn's sleep: selects for at most the time to the earliest stall deadline, then clears
     * the pending flag, then moves every queued task and connection into the lists given.
     *
     * @param nanosToDeadline nanoseconds until the earliest stall deadline, or {@link #NO_DEADLINE}
     */
    void await(long nanosToDeadline, List<Runnable> tasksOut, List<Ready> readyOut) throws IOException {
        sleeper.select(selectMillis(nanosToDeadline));
        interleaving.at("selected");
        wakeupPending.set(false); // before the drain: work recorded later wakes the next select
        interleaving.at("cleared");
        Runnable t;
        while ((t = tasks.poll()) != null) {
            tasksOut.add(t);
        }
        Ready r;
        while ((r = pollReady()) != null) {
            r.queued().set(false); // before it is served: a signal during its service queues it again
            readyOut.add(r);
        }
    }

    /**
     * One poll of the ready queue. The test point comes with the poll that finds the queue empty, so
     * a test can run a producer at the very moment after the drain's last look.
     */
    private Ready pollReady() {
        Ready r = ready.poll();
        if (r == null) {
            interleaving.at("drained");
        }
        return r;
    }

    /**
     * The select timeout for a deadline {@code nanos} away: -1 (no timeout) for none, 0 (select now)
     * when it has passed, otherwise rounded <em>up</em> to whole milliseconds, never 0, because
     * {@code select(0)} waits forever (ADR-001, section 2).
     */
    static long selectMillis(long nanos) {
        if (nanos == NO_DEADLINE) {
            return -1;
        }
        if (nanos <= 0) {
            return 0;
        }
        return nanos / 1_000_000 + (nanos % 1_000_000 == 0 ? 0 : 1);
    }
}
