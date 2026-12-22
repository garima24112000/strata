package io.github.garima24112000.strata.engine;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * One client connection as the engine sees it: its reply gate and its outbound queue (ADR-003,
 * sections 1 and 4). Created by {@link CommandExecutor#openSession}.
 *
 * <p>The gate is owned by the executor thread. The outbound queue is the only hand-off: the
 * executor adds released replies in command order, and the connection layer takes them with
 * {@link #pollReleased()} from any thread.
 */
public final class Session {
    /** Value of {@link #queuedDependency} when the session is not in the executor's waiting queue. */
    static final long NOT_QUEUED = -1;

    private final long id;
    final ReplySink sink;
    private final ConcurrentLinkedQueue<Reply> outbound = new ConcurrentLinkedQueue<>();

    // Executor thread only.
    final ArrayDeque<Slot> gate = new ArrayDeque<>();
    long queuedDependency = NOT_QUEUED;

    Session(long id, ReplySink sink) {
        this.id = id;
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /** The session's number, unique within its executor. */
    public long id() {
        return id;
    }

    /** The next released reply, in command order, or null if none is waiting. Any thread. */
    public Reply pollReleased() {
        return outbound.poll();
    }

    /** Executor thread: hand a released reply to the connection layer. */
    void deliver(Reply reply) {
        outbound.add(reply);
    }

    @Override
    public String toString() {
        return "session " + id;
    }

    /**
     * One admitted command's place in the gate: its result, the seq that must be committed before
     * the result may leave (0 for none), its own seq (0 for none), its position and its time.
     */
    record Slot(Result result, long dependency, long seq, long position, long time, boolean closeConnection, Ticket ticket) {
        Slot(Result result, long dependency, long seq, long position, long time, boolean closeConnection) {
            this(result, dependency, seq, position, time, closeConnection, Ticket.NONE);
        }

        Slot with(Ticket t) {
            return new Slot(result, dependency, seq, position, time, closeConnection, t);
        }
    }
}
