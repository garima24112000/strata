package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The event loop parks a command when a credit is missing; another thread returns credit at any
 * moment. Whatever the moment, the loop must be told (ADR-001, section 4): the failed check and the
 * record that the loop waits are one step under the credit's lock.
 *
 * <p>Each test returns the credit at every point of the loop's failed attempt: before it takes the
 * lock, after it has released the lock but before it returns, and after it has returned. If the
 * attempt then says "wait", the loop's listener (or the waiter's callback) must have been called.
 * Planted bug Q23 records the wait after the lock is released.
 */
@Tag("layer-independent")
class ParkAgainstReleaseTest {

    /** Where, in the loop's attempt, the other thread returns the credit. */
    enum Moment { BEFORE_THE_LOCK, AFTER_THE_LOCK_BEFORE_RETURNING, AFTER_RETURNING }

    /** A change another thread makes that can end the loop's wait on its connection's credit. */
    enum Change { COMMAND_RELEASED, OUTPUT_RELEASED, CONNECTION_CLOSED }

    private static final long LIMIT = 1_000;

    private static String point(Moment m, String before, String unlocked) {
        return switch (m) {
            case BEFORE_THE_LOCK -> before;
            case AFTER_THE_LOCK_BEFORE_RETURNING -> unlocked;
            case AFTER_RETURNING -> "";
        };
    }

    // ---- the connection's own credit (ConnectionCredits.tryAcquire)

    @ParameterizedTest
    @EnumSource(Moment.class)
    void connectionCreditReturnedDuringAFailedAttemptWakesTheLoop(Moment moment) {
        for (Change change : Change.values()) {
            AtomicInteger signals = new AtomicInteger();
            ConnectionCredits credits = ConnectionCredits.withListener(1, LIMIT, LIMIT, Duration.ofSeconds(60), signals::incrementAndGet);
            // The connection is at its limit: by its one unanswered command, or by its output.
            Runnable makeChange;
            if (change == Change.OUTPUT_RELEASED) {
                credits.addOutput(LIMIT);
                makeChange = () -> credits.releaseOutput(LIMIT);
            } else {
                assertEquals(ConnectionCredits.LOOK_ADMITTED, credits.tryAcquire(10));
                makeChange = change == Change.COMMAND_RELEASED ? () -> credits.releaseCommand(1, 10) : credits::close;
            }
            String at = point(moment, "look:before", "look:unlocked");
            credits.interleaving = p -> {
                if (p.equals(at)) {
                    credits.interleaving = Interleaving.NONE;
                    makeChange.run();
                }
            };
            long look = credits.tryAcquire(10);
            credits.interleaving = Interleaving.NONE;
            if (moment == Moment.AFTER_RETURNING) {
                makeChange.run();
            }
            String what = change + " " + moment + ": tryAcquire gave " + look;
            if (look == ConnectionCredits.LOOK_ADMITTED || look == ConnectionCredits.LOOK_CLOSED) {
                assertEquals(Moment.BEFORE_THE_LOCK, moment, what + " (only a change made before the look can let it in)");
            } else {
                assertTrue(look >= 0, what);
                assertTrue(signals.get() >= 1, what + ", and the loop was never signalled: it would wait forever");
                long again = credits.tryAcquire(10);
                assertTrue(again == ConnectionCredits.LOOK_ADMITTED || again == ConnectionCredits.LOOK_CLOSED,
                        what + "; looking again after the signal gave " + again);
            }
        }
    }

    @Test
    void outputCrossingTheLimitWakesALoopWaitingOnTheCommandLimit() {
        // The loop must re-look when the stall timer may start, as the blocking reader does.
        AtomicInteger signals = new AtomicInteger();
        ConnectionCredits credits = ConnectionCredits.withListener(1, LIMIT, LIMIT, Duration.ofSeconds(60), signals::incrementAndGet);
        assertEquals(ConnectionCredits.LOOK_ADMITTED, credits.tryAcquire(10));
        assertEquals(ConnectionCredits.WAIT_UNTIMED, credits.tryAcquire(10));
        credits.addOutput(LIMIT);
        assertEquals(1, signals.get());
    }

    @Test
    void theLoopIsSignalledOncePerRecordedWait() {
        AtomicInteger signals = new AtomicInteger();
        ConnectionCredits credits = ConnectionCredits.withListener(2, LIMIT, LIMIT, Duration.ofSeconds(60), signals::incrementAndGet);
        credits.tryAcquire(10);
        credits.tryAcquire(10);
        credits.releaseCommand(1, 10); // nobody recorded a wait yet
        assertEquals(0, signals.get());
        credits.tryAcquire(10);
        assertEquals(ConnectionCredits.WAIT_UNTIMED, credits.tryAcquire(10));
        credits.releaseCommand(1, 10);
        credits.releaseCommand(1, 10);
        assertEquals(1, signals.get(), "the first change takes the recorded wait; the second finds none");
    }

    // ---- inbox slots and pending-write bytes (Credits.request)

    @ParameterizedTest
    @EnumSource(Moment.class)
    void globalCreditReturnedDuringAFailedRequestGivesTheWaiterItsTurn(Moment moment) {
        for (boolean inbox : new boolean[] {true, false}) {
            Credits credits = new Credits(1, 100, 10);
            ConnectionCredits first = connection();
            ConnectionCredits second = connection();
            Credits.Request held = inbox ? credits.requestInbox(first, () -> { }) : credits.requestPendingWrite(100, first, () -> { });
            assertEquals(Credits.Request.State.GRANTED, held.poll());
            Runnable giveBack = inbox ? () -> credits.releaseInbox(1) : () -> credits.releasePendingWrite(100);
            String at = point(moment, "request:before", "request:unlocked");
            credits.interleaving = p -> {
                if (p.equals(at)) {
                    credits.interleaving = Interleaving.NONE;
                    giveBack.run();
                }
            };
            AtomicInteger turns = new AtomicInteger();
            Credits.Request r = inbox ? credits.requestInbox(second, turns::incrementAndGet)
                    : credits.requestPendingWrite(100, second, turns::incrementAndGet);
            credits.interleaving = Interleaving.NONE;
            if (moment == Moment.AFTER_RETURNING) {
                giveBack.run();
            }
            String what = (inbox ? "inbox " : "pending-write ") + moment;
            if (moment != Moment.BEFORE_THE_LOCK) {
                assertEquals(1, turns.get(), what + ": the waiter's callback must run once when its turn comes");
            }
            assertEquals(Credits.Request.State.GRANTED, r.poll(), what);
        }
    }

    @Test
    void closingTheCreditsCallsEveryWaitingLoop() {
        Credits credits = new Credits(1, 100, 10);
        ConnectionCredits a = connection();
        assertEquals(Credits.Request.State.GRANTED, credits.requestInbox(a, () -> { }).poll());
        AtomicInteger turns = new AtomicInteger();
        Credits.Request r = credits.requestInbox(connection(), turns::incrementAndGet);
        assertEquals(Credits.Request.State.WAITING, r.poll());
        credits.close();
        assertEquals(1, turns.get());
        assertEquals(Credits.Request.State.CLOSED, r.poll());
        credits.releaseInbox(1);
        assertEquals(0, credits.snapshot().inboxInUse());
        assertEquals(0, credits.snapshot().inboxWaiters());
    }

    @Test
    void aCancelledHeadLetsTheNextWaiterIn() {
        Credits credits = new Credits(16, 100, 10);
        assertEquals(Credits.Request.State.GRANTED, credits.requestPendingWrite(50, connection(), () -> { }).poll());
        Credits.Request big = credits.requestPendingWrite(100, connection(), () -> { });
        AtomicInteger turns = new AtomicInteger();
        List<String> underLock = new ArrayList<>();
        Credits.Request small = credits.requestPendingWrite(20, connection(), () -> {
            turns.incrementAndGet();
            record(credits, underLock, "the head left");
        });
        assertEquals(Credits.Request.State.WAITING, small.poll(), "first come, first served: behind the big one");
        big.cancel();
        assertEquals(1, turns.get());
        assertEquals(List.of(), underLock, "callbacks that ran while the credit lock was held");
        assertEquals(Credits.Request.State.GRANTED, small.poll());
    }

    @Test
    void callbacksRunAfterTheLockIsReleased() {
        Credits credits = new Credits(1, 100, 10);
        List<String> underLock = new ArrayList<>();
        ConnectionCredits a = connection();
        Credits.Request first = credits.requestInbox(a, () -> { });
        assertEquals(Credits.Request.State.GRANTED, first.poll());
        // Ways a waiter's turn comes: a return, its connection closing, close(); the head leaving is
        // checked in aCancelledHeadLetsTheNextWaiterIn.
        Credits.Request head = credits.requestInbox(connection(), () -> record(credits, underLock, "a return"));
        Credits.Request next = credits.requestInbox(connection(), () -> record(credits, underLock, "a second return"));
        ConnectionCredits closing = connection();
        credits.requestInbox(closing, () -> record(credits, underLock, "its connection closed"));
        credits.requestInbox(connection(), () -> record(credits, underLock, "close()"));
        credits.releaseInbox(1); // head granted
        assertEquals(Credits.Request.State.GRANTED, head.poll());
        credits.releaseInbox(1); // next granted
        assertEquals(Credits.Request.State.GRANTED, next.poll());
        closing.close();
        credits.wake(closing);
        credits.close();
        assertEquals(List.of(), underLock, "callbacks that ran while the credit lock was held");
    }

    private static void record(Credits credits, List<String> underLock, String what) {
        if (credits.lockHeldByCurrentThread()) {
            underLock.add(what);
        }
    }

    @Test
    void aRequestOfAClosedConnectionHoldsNothing() {
        Credits credits = new Credits(1, 100, 10);
        ConnectionCredits c = connection();
        c.close();
        Credits.Request r = credits.requestInbox(c, () -> { });
        assertEquals(Credits.Request.State.CLOSED, r.poll());
        assertFalse(credits.snapshot().inboxInUse() != 0);
    }

    private static ConnectionCredits connection() {
        return new ConnectionCredits(10, LIMIT, LIMIT, Duration.ofSeconds(60));
    }
}
