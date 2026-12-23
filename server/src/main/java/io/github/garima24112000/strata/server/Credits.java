package io.github.garima24112000.strata.server;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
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
 *
 * <p>The event loop never waits: it asks with {@link #requestInbox} or {@link #requestPendingWrite}
 * and either gets the credit at once or joins the same queue with a callback in place of a
 * condition (ADR-001, section 4). The check and the enqueue are one step under the lock. Callbacks
 * of waiters whose turn has come are collected under the lock and run only after it is released,
 * because a callback wakes the loop's selector, which can be a system call, and the executor (which
 * returns most credit) must not make every other thread wait for it.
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
    /** See {@link #connectionsAbandoned}. */
    private boolean abandoned;
    /** Callbacks of loop waiters whose turn came, to run after unlocking. Guarded by lock. */
    private ArrayList<Runnable> callbacks = new ArrayList<>();
    /** Points where tests run another thread's step; {@link Interleaving#NONE} in production. */
    Interleaving interleaving = Interleaving.NONE;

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

    /**
     * Waits until every credit is back and no connection is registered; false on timeout, and at once
     * if that can no longer happen ({@link #connectionsAbandoned}).
     */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while (!snapshotLocked().idle()) {
                if (abandoned || remaining <= 0) {
                    return false;
                }
                remaining = idle.awaitNanos(remaining);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The event loop died: the connections still registered will never be freed, so nothing waits for
     * them (ADR-001, section 5).
     */
    void connectionsAbandoned() {
        lock.lock();
        try {
            abandoned = true;
            idle.signalAll();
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
        List<Runnable> turns;
        lock.lock();
        try {
            if (amount < 0 || amount > pool.inUse) {
                throw new CreditViolation("returned " + amount + " " + pool.name + ", but only " + pool.inUse + " are in use");
            }
            pool.inUse -= amount;
            pool.grant();
            signalIfIdle();
            turns = takeCallbacksLocked();
        } finally {
            lock.unlock();
        }
        run(turns);
    }

    /** Wakes the waiter of a connection that just closed, so it gives up (ADR-002, section 6). */
    void wake(ConnectionCredits connection) {
        List<Runnable> turns;
        lock.lock();
        try {
            inbox.wake(connection);
            pendingWrites.wake(connection);
            turns = takeCallbacksLocked();
        } finally {
            lock.unlock();
        }
        run(turns);
    }

    /** Shutdown: every waiter gives up, and nothing is admitted from now on. */
    public void close() {
        List<Runnable> turns;
        lock.lock();
        try {
            closed = true;
            inbox.wakeAll();
            pendingWrites.wakeAll();
            idle.signalAll();
            turns = takeCallbacksLocked();
        } finally {
            lock.unlock();
        }
        run(turns);
    }

    // ---- the event loop's path: never waits (ADR-001, section 4)

    /** An inbox slot for the event loop; see {@link Request}. */
    public Request requestInbox(ConnectionCredits connection, Runnable onTurn) {
        return request(inbox, 1, connection, onTurn);
    }

    /** Pending-write credit for the event loop, first come, first served; see {@link Request}. */
    public Request requestPendingWrite(long bytes, ConnectionCredits connection, Runnable onTurn) {
        return request(pendingWrites, Math.min(bytes, pendingWrites.limit), connection, onTurn);
    }

    private Request request(Pool pool, long amount, ConnectionCredits connection, Runnable onTurn) {
        interleaving.at("request:before");
        Request r;
        lock.lock();
        try {
            if (closed || connection.isClosed()) {
                r = new Request(pool, amount, connection, null, false);
            } else if (pool.queue.isEmpty() && pool.inUse + amount <= pool.limit) {
                pool.inUse += amount;
                r = new Request(pool, amount, connection, null, true);
            } else {
                Waiter w = new Waiter(amount, connection, onTurn);
                pool.queue.addLast(w); // in the same step as the failed check
                r = new Request(pool, amount, connection, w, false);
            }
        } finally {
            lock.unlock();
        }
        interleaving.at("request:unlocked");
        return r;
    }

    /** Whether the calling thread holds the credit lock (tests: callbacks must run after unlocking). */
    boolean lockHeldByCurrentThread() {
        return lock.isHeldByCurrentThread();
    }

    private List<Runnable> takeCallbacksLocked() {
        if (callbacks.isEmpty()) {
            return List.of();
        }
        List<Runnable> taken = callbacks;
        callbacks = new ArrayList<>();
        return taken;
    }

    private static void run(List<Runnable> turns) {
        for (Runnable r : turns) {
            r.run();
        }
    }

    /**
     * The event loop's ask for an inbox slot or pending-write credit. It holds the credit at once,
     * or waits in the pool's queue; when its turn comes the callback given with it is called (after
     * the lock is released), and the loop then calls {@link #poll}. Used by the loop thread only.
     */
    public final class Request {
        /** What {@link #poll} found. */
        public enum State {
            /** The credit is held; from now on the caller's ticket owns it. */
            GRANTED,
            /** Still in the queue. */
            WAITING,
            /** The credits or the connection closed: nothing is held, the request is over. */
            CLOSED,
        }

        private final Pool pool;
        private final long amount;
        private final ConnectionCredits connection;
        private final Waiter waiter;
        private final boolean grantedAtOnce;
        private boolean done;

        private Request(Pool pool, long amount, ConnectionCredits connection, Waiter waiter, boolean grantedAtOnce) {
            this.pool = pool;
            this.amount = amount;
            this.connection = connection;
            this.waiter = waiter;
            this.grantedAtOnce = grantedAtOnce;
        }

        /** The amount asked for (and held once granted). */
        public long amount() {
            return amount;
        }

        /**
         * GRANTED once (the credit is then the caller's), WAITING, or CLOSED (whatever was granted
         * has been given back). After GRANTED or CLOSED the request is over.
         */
        public State poll() {
            List<Runnable> turns;
            State state;
            lock.lock();
            try {
                if (done) {
                    throw new IllegalStateException("the request is over");
                }
                if (closed || connection.isClosed()) {
                    giveUpLocked();
                    state = State.CLOSED;
                } else if (grantedLocked()) {
                    done = true;
                    state = State.GRANTED;
                } else {
                    state = State.WAITING;
                }
                turns = takeCallbacksLocked();
            } finally {
                lock.unlock();
            }
            run(turns);
            return state;
        }

        /** The loop gives up (its connection closed, or shutdown): nothing is held afterwards. */
        public void cancel() {
            List<Runnable> turns;
            lock.lock();
            try {
                if (done) {
                    return;
                }
                giveUpLocked();
                turns = takeCallbacksLocked();
            } finally {
                lock.unlock();
            }
            run(turns);
        }

        private boolean grantedLocked() {
            return grantedAtOnce || (waiter != null && waiter.granted);
        }

        /** Leaves the queue (if the head left, the next are checked at once), or gives a granted credit back. */
        private void giveUpLocked() {
            done = true;
            if (grantedLocked()) {
                pool.inUse -= amount;
                pool.grant();
                signalIfIdle();
            } else if (waiter != null) {
                pool.leave(waiter);
            }
        }
    }

    private void signalIfIdle() {
        if (inbox.inUse == 0 && pendingWrites.inUse == 0 && connections == 0 && registered == 0) {
            idle.signalAll();
        }
    }

    /** One waiter: a reader on its condition, or the event loop with a callback. Guarded by lock. */
    private final class Waiter {
        final long amount;
        final ConnectionCredits connection;
        final Condition turn;
        final Runnable onTurn;
        boolean granted;

        Waiter(long amount, ConnectionCredits connection, Runnable onTurn) {
            this.amount = amount;
            this.connection = connection;
            this.onTurn = onTurn;
            this.turn = onTurn == null ? lock.newCondition() : null;
        }

        /** Its turn came, or it must look again: a reader is signalled now, a callback runs after unlocking. */
        void notifyLocked() {
            if (onTurn == null) {
                turn.signal();
            } else {
                callbacks.add(onTurn);
            }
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
            List<Runnable> turns = List.of();
            lock.lock();
            try {
                if (closed || connection.isClosed()) {
                    return false;
                }
                if (queue.isEmpty() && inUse + amount <= limit) {
                    inUse += amount;
                    return true;
                }
                Waiter w = new Waiter(amount, connection, null);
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
                turns = takeCallbacksLocked();
                lock.unlock();
                run(turns);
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
                head.notifyLocked();
            }
        }

        void wake(ConnectionCredits connection) {
            for (Waiter w : queue) {
                if (w.connection == connection) {
                    w.notifyLocked();
                }
            }
        }

        void wakeAll() {
            for (Waiter w : queue) {
                w.notifyLocked();
            }
        }
    }
}
