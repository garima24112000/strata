package io.github.garima24112000.strata.server;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The credits shared by every connection (ADR-002, section 4): executor inbox slots, pending-write
 * bytes, and connections. One lock guards them all; per-connection credits are in
 * {@link ConnectionCredits}, under their own locks. No thread holds this lock and a connection's at
 * once (lock order, were it ever needed: the connection's first, then this one).
 *
 * <p>Inbox slots and pending-write bytes are handed out first come, first served: waiters form a
 * queue, and only the head is admitted, when its amount fits. A waiter that gives up leaves the
 * queue, and if it was the head the next waiters are checked at once.
 *
 * <p>Waiting is for connection threads only. Returns never wait (the executor makes them).
 */
public final class Credits {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition idle = lock.newCondition();
    private final Pool inbox;
    private final Pool pendingWrites;
    private final int maxConnections;
    // Guarded by lock.
    private int connections;
    private int registered;
    private boolean closed;

    public Credits(int inboxSlots, long pendingWriteBytes, int maxConnections) {
        this.inbox = new Pool("inbox slots", inboxSlots);
        this.pendingWrites = new Pool("pending-write bytes", pendingWriteBytes);
        this.maxConnections = maxConnections;
    }

    /** What is in use now; all zero when the server is idle. */
    public record Snapshot(long inboxInUse, long pendingWriteInUse, int connections, int registered,
            int inboxWaiters, int pendingWriteWaiters, boolean closed) {
        public boolean idle() {
            return inboxInUse == 0 && pendingWriteInUse == 0 && connections == 0 && registered == 0
                    && inboxWaiters == 0 && pendingWriteWaiters == 0;
        }
    }

    public Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(inbox.inUse, pendingWrites.inUse, connections, registered, inbox.queue.size(),
                    pendingWrites.queue.size(), closed);
        } finally {
            lock.unlock();
        }
    }

    /** Waits until every credit is back and no connection is registered; false on timeout. */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while (!snapshotLocked().idle()) {
                if (remaining <= 0) {
                    return false;
                }
                remaining = idle.awaitNanos(remaining);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private Snapshot snapshotLocked() {
        return new Snapshot(inbox.inUse, pendingWrites.inUse, connections, registered, inbox.queue.size(),
                pendingWrites.queue.size(), closed);
    }

    // ---- connections: accept -> socket close; registered: accept -> the connection's state is freed

    /** Takes a connection's place, or false at the limit or after close. Never waits. */
    public boolean tryAcquireConnection() {
        lock.lock();
        try {
            if (closed || connections >= maxConnections) {
                return false;
            }
            connections++;
            registered++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** The connection's socket closed. */
    public void releaseConnection() {
        lock.lock();
        try {
            if (connections <= 0) {
                throw new CreditViolation("a connection was released, but none is open");
            }
            connections--;
            signalIfIdle();
        } finally {
            lock.unlock();
        }
    }

    /** The connection's state was freed (its last reply released, its writer gone). */
    public void deregister() {
        lock.lock();
        try {
            if (registered <= 0) {
                throw new CreditViolation("a connection was deregistered, but none is registered");
            }
            registered--;
            signalIfIdle();
        } finally {
            lock.unlock();
        }
    }

    // ---- inbox slots and pending-write bytes

    /**
     * Waits for an inbox slot. Returns false, having taken nothing, if the credits are closed or
     * {@code connection} closes while it waits.
     */
    public boolean acquireInbox(ConnectionCredits connection) throws InterruptedException {
        return inbox.acquire(1, connection);
    }

    public void releaseInbox(long slots) {
        release(inbox, slots);
    }

    /** Waits for pending-write credit, first come, first served. As {@link #acquireInbox} otherwise. */
    public boolean acquirePendingWrite(long bytes, ConnectionCredits connection) throws InterruptedException {
        return pendingWrites.acquire(Math.min(bytes, pendingWrites.limit), connection);
    }

    public void releasePendingWrite(long bytes) {
        release(pendingWrites, bytes);
    }

    private void release(Pool pool, long amount) {
        if (amount == 0) {
            return;
        }
        lock.lock();
        try {
            if (amount < 0 || amount > pool.inUse) {
                throw new CreditViolation("returned " + amount + " " + pool.name + ", but only " + pool.inUse + " are in use");
            }
            pool.inUse -= amount;
            pool.grant();
            signalIfIdle();
        } finally {
            lock.unlock();
        }
    }

    /** Wakes the waiter of a connection that just closed, so it gives up (ADR-002, section 6). */
    void wake(ConnectionCredits connection) {
        lock.lock();
        try {
            inbox.wake(connection);
            pendingWrites.wake(connection);
        } finally {
            lock.unlock();
        }
    }

    /** Shutdown: every waiter gives up, and nothing is admitted from now on. */
    public void close() {
        lock.lock();
        try {
            closed = true;
            inbox.wakeAll();
            pendingWrites.wakeAll();
            idle.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void signalIfIdle() {
        if (inbox.inUse == 0 && pendingWrites.inUse == 0 && connections == 0 && registered == 0) {
            idle.signalAll();
        }
    }

    /** One waiting reader. Guarded by lock. */
    private final class Waiter {
        final long amount;
        final ConnectionCredits connection;
        final Condition turn = lock.newCondition();
        boolean granted;

        Waiter(long amount, ConnectionCredits connection) {
            this.amount = amount;
            this.connection = connection;
        }
    }

    /** A credit with a first-come-first-served queue of waiters. Guarded by lock. */
    private final class Pool {
        final String name;
        final long limit;
        long inUse;
        final ArrayDeque<Waiter> queue = new ArrayDeque<>();

        Pool(String name, long limit) {
            this.name = name;
            this.limit = limit;
        }

        boolean acquire(long amount, ConnectionCredits connection) throws InterruptedException {
            lock.lock();
            try {
                if (closed || connection.isClosed()) {
                    return false;
                }
                if (queue.isEmpty() && inUse + amount <= limit) {
                    inUse += amount;
                    return true;
                }
                Waiter w = new Waiter(amount, connection);
                queue.addLast(w);
                try {
                    while (!w.granted && !closed && !connection.isClosed()) {
                        w.turn.await();
                    }
                } finally {
                    if (!w.granted) {
                        leave(w);
                    }
                }
                if (w.granted && (closed || connection.isClosed())) {
                    // Granted just as it gave up: give the credit back so it is not lost.
                    inUse -= amount;
                    grant();
                    signalIfIdle();
                    return false;
                }
                return w.granted;
            } finally {
                lock.unlock();
            }
        }

        /** A waiter gives up. If it was the head, the next waiters may fit now: check at once. */
        private void leave(Waiter w) {
            boolean wasHead = queue.peekFirst() == w;
            queue.remove(w);
            if (wasHead) {
                grant();
            }
        }

        /** Admits waiters from the head while each fits. */
        void grant() {
            Waiter head;
            while ((head = queue.peekFirst()) != null && inUse + head.amount <= limit) {
                queue.removeFirst();
                inUse += head.amount;
                head.granted = true;
                head.turn.signal();
            }
        }

        void wake(ConnectionCredits connection) {
            for (Waiter w : queue) {
                if (w.connection == connection) {
                    w.turn.signal();
                }
            }
        }

        void wakeAll() {
            for (Waiter w : queue) {
                w.turn.signal();
            }
        }
    }
}
