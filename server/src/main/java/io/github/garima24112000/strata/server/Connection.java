package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Session;
import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One client connection, as everything above the connection layer sees it (ADR-001, section 1):
 * its credits, its session, closing, and the final credit check. How bytes are read and written
 * is the subclass's: {@link ThreadConnection} (a reader and a writer virtual thread) or the event
 * loop's connection.
 */
abstract class Connection {
    final long id;
    final StrataServer server;
    final ConnectionCredits credits;
    final Session session;
    /** Commands executed (for tests that wait for the executor to reach a point). */
    final AtomicLong executed = new AtomicLong();
    final SocketChannel channel;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** The client ended its input: no more commands (ADR-002, section 6). */
    volatile boolean inputEnded;

    Connection(long id, SocketChannel channel, StrataServer server) {
        this.id = id;
        this.channel = channel;
        this.server = server;
        ServerConfig c = server.config;
        this.credits = ConnectionCredits.withListener(c.maxUnansweredCommands(), c.maxUnansweredRequestBytes(),
                c.outputSoftLimit(), c.stallTime(), this::wake);
        this.session = server.executor.openSession(this::wake);
    }

    /** Starts reading and writing. Called once, after the server has registered the connection. */
    abstract void start();

    /**
     * Replies were released, or credit came back: the layer looks at this connection again. Any
     * thread; returns at once.
     */
    abstract void wake();

    /** Shutdown (a): admit nothing more; the socket stays open for the replies. Any thread. */
    abstract void stopAdmitting();

    /** Waits, at most {@code limit}, until the connection admits nothing more after {@link #stopAdmitting}. */
    abstract void awaitAdmissionStopped(Duration limit) throws InterruptedException;

    /** Whether admission is waiting for this connection's own credit (tests). */
    abstract boolean waitsForConnectionCredit();

    /** Whether the connection saw end of input (tests). */
    boolean inputEnded() {
        return inputEnded;
    }

    boolean isClosed() {
        return closed.get();
    }

    /**
     * Closes the socket and gives back the connection's place (ADR-002, section 6). Admitted
     * commands still execute; their replies are discarded, and the connection's state is freed
     * when the last one is released. Once only; any thread; never waits for the connection layer.
     */
    void close(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        server.log.info("connection " + id + " closed: " + reason);
        try {
            channel.close();
        } catch (IOException e) {
            server.log.warn("connection " + id + ": error while closing the socket: " + e.getMessage());
        }
        credits.close();
        server.credits.wake(credits);
        server.credits.releaseConnection();
        wake();
    }

    /** The stall rule fired (ADR-002, section 4): log why, then close. */
    void stalled() {
        ConnectionCredits.Snapshot s = credits.snapshot();
        String reason = "stall rule: reading stopped by the output limit and no reply bytes accepted for "
                + server.config.stallTime().toMillis() + " ms (counted output " + s.output() + " bytes, "
                + s.commands() + " unanswered commands)";
        server.log.warn("connection " + id + ": " + reason);
        close(reason);
    }

    /**
     * The connection's end, once every admitted command's reply has been released and written or
     * discarded: its credits must all be back; then its state is freed.
     */
    void freed() {
        ConnectionCredits.Snapshot left = credits.snapshot();
        if (left.commands() != 0 || left.requestBytes() != 0 || left.output() != 0) {
            throw new CreditViolation("connection " + id + " ended holding credit: " + left);
        }
        server.deregister(this);
    }
}
