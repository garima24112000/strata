package io.github.garima24112000.strata.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A test connection: a session whose sink collects every released reply, in order, on the executor
 * thread. Because the sink runs before the executor takes its next item, the replies are complete
 * as soon as a later {@code call} has returned; {@link #awaitReplies} is for releases made on other
 * threads.
 */
final class Client {
    private final CommandExecutor executor;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition arrived = lock.newCondition();
    private final List<Reply> received = new ArrayList<>();
    final Session session;

    Client(CommandExecutor executor) {
        this.executor = executor;
        Holder holder = new Holder();
        this.session = executor.openSession(holder::released);
        holder.session = session;
    }

    private final class Holder {
        volatile Session session;

        void released() {
            lock.lock();
            try {
                Reply r;
                while ((r = session.pollReleased()) != null) {
                    received.add(r);
                }
                arrived.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    void send(Command... commands) {
        for (Command c : commands) {
            executor.submit(session, c);
        }
    }

    /** Every reply released so far, in order. */
    List<Reply> replies() {
        lock.lock();
        try {
            return List.copyOf(received);
        } finally {
            lock.unlock();
        }
    }

    List<Result> results() {
        return Cmd.results(replies());
    }

    /** Waits until at least {@code n} replies have been released; fails after the time limit. */
    List<Reply> awaitReplies(int n, Duration limit) throws InterruptedException {
        long remaining = limit.toNanos();
        lock.lock();
        try {
            while (received.size() < n) {
                if (remaining <= 0) {
                    throw new AssertionError("expected " + n + " replies within " + limit + ", got " + received.size() + ": " + received);
                }
                remaining = arrived.awaitNanos(remaining);
            }
            return List.copyOf(received);
        } finally {
            lock.unlock();
        }
    }
}
