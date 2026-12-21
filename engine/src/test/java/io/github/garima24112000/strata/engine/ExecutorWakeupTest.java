package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;

/**
 * A commit report that arrives while the executor is parked inside a ticket callback (for example
 * waiting for a connection's credit lock) must not be lost (journal, step 2.4). The callback's lock
 * wait consumes the thread's park permit, so the permit cannot be the executor's only wake-up.
 */
class ExecutorWakeupTest {

    /** A ticket whose {@code released()} waits for a lock the test holds. */
    private static final class BlockingTicket extends TicketTest.RecordingTicket {
        private final ReentrantLock lock;

        BlockingTicket(ReentrantLock lock) {
            this.lock = lock;
        }

        @Override
        public void released() {
            lock.lock();
            try {
                super.released();
            } finally {
                lock.unlock();
            }
        }
    }

    @Test
    void aReportMadeWhileACallbackWaitsForALockIsApplied() throws Exception {
        try (Harness h = new Harness()) {
            Client c = h.client();
            ReentrantLock lock = new ReentrantLock();
            lock.lock();
            try {
                h.executor.submit(c.session, set("a", "1"), new BlockingTicket(lock));
                h.executor.submit(c.session, set("b", "2"), new TicketTest.RecordingTicket());
                assertTrue(h.stage.awaitSubmitted(2, Duration.ofSeconds(10)));
                h.stage.releaseThrough(1); // the executor releases a's reply and waits in its callback
                long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (!lock.hasQueuedThreads()) {
                    assertTrue(System.nanoTime() < end, "the executor never reached the callback");
                    Thread.onSpinWait();
                }
                h.stage.releaseThrough(2); // reported (and unparked) while the executor waits for the lock
            } finally {
                lock.unlock();
            }
            assertEquals(2, c.awaitReplies(2, Duration.ofSeconds(5)).size(), "b's reply is released without any other event");
        }
    }

    /**
     * The same interleaving while the idle executor's park has a time limit (ADR-009, section 4): a
     * key that can expire is committed first, and the idle tick is one hour, so the timed park must
     * still end on the wake-up flag, not on the permit or the deadline (planted E21).
     */
    @Test
    void aReportMadeWhileACallbackWaitsForALockIsAppliedDuringATimedPark() throws Exception {
        try (Harness h = new Harness()) {
            Client setup = h.client();
            setup.send(Cmd.setPx("z", "v", Duration.ofHours(2).toMillis()));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(1, (int) h.view(StoreView::volatileCount), "the idle executor parks with a time limit");
            Client c = h.client();
            ReentrantLock lock = new ReentrantLock();
            lock.lock();
            try {
                h.executor.submit(c.session, set("a", "1"), new BlockingTicket(lock));
                h.executor.submit(c.session, set("b", "2"), new TicketTest.RecordingTicket());
                assertTrue(h.stage.awaitSubmitted(3, Duration.ofSeconds(10)));
                h.stage.releaseThrough(2); // the executor releases a's reply and waits in its callback
                long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (!lock.hasQueuedThreads()) {
                    assertTrue(System.nanoTime() < end, "the executor never reached the callback");
                    Thread.onSpinWait();
                }
                h.stage.releaseThrough(3); // reported (and unparked) while the executor waits for the lock
            } finally {
                lock.unlock();
            }
            assertEquals(2, c.awaitReplies(2, Duration.ofSeconds(5)).size(), "b's reply is released without any other event");
        }
    }
}
