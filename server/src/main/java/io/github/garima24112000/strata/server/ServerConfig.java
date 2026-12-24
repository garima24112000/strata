package io.github.garima24112000.strata.server;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Objects;

/**
 * Server settings. The defaults are ADR-002's (section 4 bounds, section 7 listening address);
 * tests use smaller values through the {@code with...} methods.
 *
 * @param bind address to listen on; {@code 127.0.0.1} by default (ADR-002, section 7)
 * @param port TCP port; 6380 by default, so as not to clash with a local Redis on 6379; 0 picks a free one
 * @param maxConnections connections open at once
 * @param maxUnansweredCommands commands per connection admitted and not yet released by the gate
 * @param maxUnansweredRequestBytes request bytes per connection admitted and not yet released
 * @param outputSoftLimit counted output bytes per connection at which reading stops
 * @param replyOverhead bytes counted per reply on top of its payload
 * @param inboxSlots commands admitted and not yet taken by the executor, over all connections
 * @param pendingWriteBytes request bytes of write-class commands not yet committed or failed
 * @param stallTime how long a connection stopped by the output limit may accept no reply bytes
 *     before it is closed (the stall rule)
 * @param shutdownTimeout the whole shutdown, after which open connections are closed
 * @param socketSendBuffer the accepted sockets' SO_SNDBUF, or 0 for the system default
 * @param connectionLayer which connection layer reads and writes the sockets (ADR-001); the event
 *     loop by default (ADR-001, section 6), the virtual-thread server with {@code --server threads}
 * @param loopCommandsPerTurn the event loop only: commands one connection may have admitted in one
 *     turn of the loop, so a client pipelining small commands cannot hold the loop (ADR-001, section 2)
 * @param loopRepliesPerTurn the event loop only: replies one connection may have written in one turn
 *     (besides the 64 KiB limit), so a backlog of small replies cannot hold the loop either
 * @param persistence whether and where writes are kept; {@link Main} opens the log it names. A server started with a commit stage
 *     of its own does not look at it
 */
public record ServerConfig(
        InetAddress bind,
        int port,
        int maxConnections,
        int maxUnansweredCommands,
        long maxUnansweredRequestBytes,
        long outputSoftLimit,
        int replyOverhead,
        int inboxSlots,
        long pendingWriteBytes,
        Duration stallTime,
        Duration shutdownTimeout,
        int socketSendBuffer,
        Layer connectionLayer,
        int loopCommandsPerTurn,
        int loopRepliesPerTurn,
        Persistence persistence) {

    /** The connection layers (ADR-001). */
    public enum Layer {
        /** A reader and a writer virtual thread per connection (Section 2). */
        THREADS,
        /** One NIO selector loop thread for every connection (Section 3). */
        EVENT_LOOP,
    }

    public static final int DEFAULT_PORT = 6380;
    /** ADR-001, section 2: chosen from the measurements of step 3.2 (results log). */
    public static final int DEFAULT_LOOP_COMMANDS_PER_TURN = 64;
    /** ADR-001, section 2: chosen from the measurements of step 3.2 (results log). */
    public static final int DEFAULT_LOOP_REPLIES_PER_TURN = 256;
    /** ADR-008: the largest request; the pending-write limit must be at least this. */
    public static final long MAX_REQUEST_BYTES = 128L << 20;

    public ServerConfig {
        Objects.requireNonNull(bind, "bind");
        Objects.requireNonNull(stallTime, "stallTime");
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
        Objects.requireNonNull(connectionLayer, "connectionLayer");
        Objects.requireNonNull(persistence, "persistence");
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        positive("maxConnections", maxConnections);
        positive("maxUnansweredCommands", maxUnansweredCommands);
        positive("maxUnansweredRequestBytes", maxUnansweredRequestBytes);
        positive("outputSoftLimit", outputSoftLimit);
        positive("inboxSlots", inboxSlots);
        positive("pendingWriteBytes", pendingWriteBytes);
        positive("loopCommandsPerTurn", loopCommandsPerTurn);
        positive("loopRepliesPerTurn", loopRepliesPerTurn);
        if (replyOverhead < 0 || socketSendBuffer < 0) {
            throw new IllegalArgumentException("replyOverhead and socketSendBuffer must not be negative");
        }
        if (stallTime.isNegative() || stallTime.isZero() || shutdownTimeout.isNegative() || shutdownTimeout.isZero()) {
            throw new IllegalArgumentException("stallTime and shutdownTimeout must be positive");
        }
    }

    private static void positive(String name, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive: " + value);
        }
    }

    /** ADR-002's defaults (127.0.0.1:6380 and the section 4 bounds) and ADR-001's default server, the event loop. */
    public static ServerConfig defaults() {
        return new ServerConfig(loopback(), DEFAULT_PORT, 10_000, 1_024, 16L << 20, 16L << 20,
                64, 16_384, 256L << 20, Duration.ofSeconds(60), Duration.ofSeconds(10), 0,
                Layer.EVENT_LOOP, DEFAULT_LOOP_COMMANDS_PER_TURN,
                DEFAULT_LOOP_REPLIES_PER_TURN, Persistence.DEFAULT);
    }

    static InetAddress loopback() {
        try {
            return InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1});
        } catch (UnknownHostException e) {
            throw new AssertionError(e); // four bytes are always a valid address
        }
    }

    public ServerConfig withBind(InetAddress v) {
        return new ServerConfig(v, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withPort(int v) {
        return new ServerConfig(bind, v, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withMaxConnections(int v) {
        return new ServerConfig(bind, port, v, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withMaxUnansweredCommands(int v) {
        return new ServerConfig(bind, port, maxConnections, v, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withMaxUnansweredRequestBytes(long v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, v, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withOutputSoftLimit(long v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, v,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withInboxSlots(int v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, v, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withPendingWriteBytes(long v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, v, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withStallTime(Duration v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, v, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withShutdownTimeout(Duration v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, v, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withSocketSendBuffer(int v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, v,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withConnectionLayer(Layer v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                v, loopCommandsPerTurn, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withLoopCommandsPerTurn(int v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, v, loopRepliesPerTurn, persistence);
    }

    public ServerConfig withLoopRepliesPerTurn(int v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, v, persistence);
    }

    public ServerConfig withPersistence(Persistence v) {
        return new ServerConfig(bind, port, maxConnections, maxUnansweredCommands, maxUnansweredRequestBytes, outputSoftLimit,
                replyOverhead, inboxSlots, pendingWriteBytes, stallTime, shutdownTimeout, socketSendBuffer,
                connectionLayer, loopCommandsPerTurn, loopRepliesPerTurn, v);
    }
}
