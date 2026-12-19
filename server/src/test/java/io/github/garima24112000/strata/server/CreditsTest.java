package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.server.ConnectionCredits.Admission;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Every bound of ADR-002, section 4, without sockets. Waiting readers run on virtual threads. */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class CreditsTest {
    private static final Duration LONG = Duration.ofSeconds(60);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stop() {
        threads.shutdownNow();
    }

    private <T> Future<T> run(Callable<T> task) {
        return threads.submit(task);
    }

    private static <T> T done(Future<T> f) throws Exception {
        return f.get(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static ConnectionCredits connection() {
        return new ConnectionCredits(3, 100, 1_000, LONG);
    }

    @Test
    void connectionCountStopsAtItsLimit() {
        Credits c = new Credits(10, 100, 2);
        assertTrue(c.tryAcquireConnection());
        assertTrue(c.tryAcquireConnection());
        assertFalse(c.tryAcquireConnection());
        c.releaseConnection();
        c.deregister();
        assertTrue(c.tryAcquireConnection());
    }

    @Test
    void unansweredCommandsStopAtTheLimitAndResumeOnRelease() throws Exception {
        ConnectionCredits conn = connection();
        for (int i = 0; i < 3; i++) {
            assertEquals(Admission.ADMITTED, conn.acquire(1));
        }
        Future<Admission> fourth = run(() -> conn.acquire(1));
        TestServer.await("the reader waits", () -> !fourth.isDone() && waiting(conn));
        conn.releaseCommand(1, 1);
        assertEquals(Admission.ADMITTED, done(fourth));
    }

    @Test
    void requestBytesStopAtTheLimitButTheFirstCommandIsAlwaysAdmitted() throws Exception {
        ConnectionCredits conn = connection();
        assertEquals(Admission.ADMITTED, conn.acquire(5_000), "nothing unanswered: admitted however large");
        Future<Admission> next = run(() -> conn.acquire(1));
        TestServer.await("the reader waits", () -> waiting(conn));
        conn.releaseCommand(1, 5_000);
        assertEquals(Admission.ADMITTED, done(next));
        assertEquals(Admission.ADMITTED, conn.acquire(99));
        Future<Admission> over = run(() -> conn.acquire(1)); // 1 + 99 + 1 > 100
        TestServer.await("the reader waits", () -> waiting(conn));
        conn.releaseCommand(1, 99);
        assertEquals(Admission.ADMITTED, done(over));
    }

    @Test
    void outputStopsReadingUntilItIsWritten() throws Exception {
        ConnectionCredits conn = connection();
        conn.addOutput(1_000);
        Future<Admission> next = run(() -> conn.acquire(1));
        TestServer.await("the reader waits", () -> waiting(conn));
        conn.releaseOutput(500);
        assertEquals(Admission.ADMITTED, done(next));
    }

    @Test
    void stallRuleEndsAWaitWithNoOutputProgress() throws Exception {
        ConnectionCredits conn = new ConnectionCredits(3, 100, 1_000, Duration.ofMillis(100));
        conn.addOutput(1_000);
        conn.writeStarted(); // released reply bytes wait on a socket that accepts nothing
        assertEquals(Admission.STALLED, done(run(() -> conn.acquire(1))));
    }

    @Test
    void outputHeldForACommitDoesNotRunTheStallTimer() throws Exception {
        ConnectionCredits conn = new ConnectionCredits(3, 100, 1_000, Duration.ofMillis(100));
        conn.addOutput(1_000); // counted, but no write is under way: the replies wait for a commit
        Future<Admission> next = run(() -> conn.acquire(1));
        TestServer.await("the reader waits", () -> waiting(conn));
        Thread.sleep(300); // three stall times pass: the rule needs wall time to be shown not to fire
        assertTrue(!next.isDone(), "still waiting, not stalled");
        conn.writeStarted();
        assertEquals(Admission.STALLED, done(next), "a write that the socket never accepts starts the timer");
    }

    @Test
    void awaitEndAppliesTheStallRuleAndEndsOnClose() throws Exception {
        ConnectionCredits stalled = new ConnectionCredits(3, 100, 1_000, Duration.ofMillis(100));
        stalled.addOutput(1_000);
        stalled.writeStarted();
        assertEquals(Admission.STALLED, done(run(stalled::awaitEnd)));

        ConnectionCredits closing = connection();
        Future<Admission> end = run(closing::awaitEnd);
        TestServer.await("waits", () -> waiting(closing));
        closing.close();
        assertEquals(Admission.CLOSED, done(end));
    }

    @Test
    void closingWakesAWaitingReader() throws Exception {
        ConnectionCredits conn = connection();
        conn.addOutput(1_000);
        Future<Admission> next = run(() -> conn.acquire(1));
        TestServer.await("the reader waits", () -> waiting(conn));
        conn.close();
        assertEquals(Admission.CLOSED, done(next));
    }

    @Test
    void inboxSlotsStopAtTheLimit() throws Exception {
        Credits c = new Credits(2, 100, 10);
        ConnectionCredits conn = connection();
        assertTrue(c.acquireInbox(conn));
        assertTrue(c.acquireInbox(conn));
        Future<Boolean> third = run(() -> c.acquireInbox(conn));
        TestServer.await("the reader waits", () -> c.snapshot().inboxWaiters() == 1);
        c.releaseInbox(1);
        assertTrue(done(third));
        c.releaseInbox(2);
        assertEquals(0, c.snapshot().inboxInUse());
    }

    @Test
    void pendingWriteCreditIsFirstComeFirstServed() throws Exception {
        Credits c = new Credits(10, 100, 10);
        ConnectionCredits a = connection();
        ConnectionCredits b = connection();
        ConnectionCredits other = connection();
        assertTrue(c.acquirePendingWrite(90, other));
        Future<Boolean> large = run(() -> c.acquirePendingWrite(50, a));
        TestServer.await("the large write waits", () -> c.snapshot().pendingWriteWaiters() == 1);
        Future<Boolean> small = run(() -> c.acquirePendingWrite(5, b)); // would fit now, but arrived later
        TestServer.await("the small write waits behind it", () -> c.snapshot().pendingWriteWaiters() == 2);
        assertFalse(small.isDone(), "a later small write never overtakes an earlier large one");
        c.releasePendingWrite(40); // 50 in use: the large write fits (100), the small one then does not
        assertTrue(done(large));
        TestServer.await("only the small write waits", () -> c.snapshot().pendingWriteWaiters() == 1);
        c.releasePendingWrite(5);
        assertTrue(done(small));
    }

    @Test
    void whenTheHeadWaiterLeavesTheNextAreAdmittedAtOnce() throws Exception {
        Credits c = new Credits(10, 100, 10);
        ConnectionCredits large = connection();
        ConnectionCredits small1 = connection();
        ConnectionCredits small2 = connection();
        assertTrue(c.acquirePendingWrite(90, connection()));
        Future<Boolean> head = run(() -> c.acquirePendingWrite(50, large));
        TestServer.await("the large write waits", () -> c.snapshot().pendingWriteWaiters() == 1);
        Future<Boolean> s1 = run(() -> c.acquirePendingWrite(5, small1));
        TestServer.await("small 1 waits", () -> c.snapshot().pendingWriteWaiters() == 2);
        Future<Boolean> s2 = run(() -> c.acquirePendingWrite(5, small2));
        TestServer.await("small 2 waits", () -> c.snapshot().pendingWriteWaiters() == 3);

        large.close(); // its connection closes: the head gives up
        c.wake(large);

        assertFalse(done(head), "the head gave up");
        assertTrue(done(s1), "the next waiter fits and is admitted without any credit returning");
        assertTrue(done(s2));
        assertEquals(100, c.snapshot().pendingWriteInUse());
    }

    @Test
    void closeWakesEveryWaiterAndAdmitsNothingMore() throws Exception {
        Credits c = new Credits(1, 100, 10);
        ConnectionCredits conn = connection();
        assertTrue(c.acquireInbox(conn));
        Future<Boolean> waiting = run(() -> c.acquireInbox(conn));
        TestServer.await("waits", () -> c.snapshot().inboxWaiters() == 1);
        c.close();
        assertFalse(done(waiting));
        c.releaseInbox(1);
        assertFalse(c.acquireInbox(conn));
        assertFalse(c.tryAcquireConnection());
    }

    @Test
    void returningMoreThanWasTakenIsABug() throws Exception {
        Credits c = new Credits(2, 100, 2);
        ConnectionCredits conn = connection();
        assertTrue(c.acquirePendingWrite(10, conn));
        assertThrows(CreditViolation.class, () -> c.releasePendingWrite(11));
        assertThrows(CreditViolation.class, () -> c.releaseInbox(1));
        assertThrows(CreditViolation.class, c::releaseConnection);
        assertThrows(CreditViolation.class, c::deregister);
        assertEquals(Admission.ADMITTED, conn.acquire(5));
        assertThrows(CreditViolation.class, () -> conn.releaseCommand(2, 5));
        assertThrows(CreditViolation.class, () -> conn.releaseCommand(1, 6));
        conn.addOutput(10);
        assertThrows(CreditViolation.class, () -> conn.releaseOutput(11));
    }

    /** Whether a reader is parked in this connection's acquire (checked through the lock's queue). */
    private static boolean waiting(ConnectionCredits conn) {
        return conn.hasWaiter();
    }
}
