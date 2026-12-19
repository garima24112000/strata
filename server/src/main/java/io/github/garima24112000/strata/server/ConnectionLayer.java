package io.github.garima24112000.strata.server;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.time.Duration;

/**
 * How connections read and write (ADR-001, section 1): the only part of the server that differs
 * between the virtual-thread server and the event loop. {@link StrataServer} creates one at start
 * and calls nothing else of it.
 */
interface ConnectionLayer {

    /** Starts the layer's own threads, if any; called once, before the first connection. */
    default void start() {
    }

    /**
     * A connection for a channel just accepted (its connection credit already taken), not yet
     * started. If this throws, the server closes the channel and returns the credit.
     */
    Connection open(long id, SocketChannel channel, StrataServer server) throws IOException;

    /**
     * The server has stopped every connection (or given up on them): the layer stops its own
     * threads, waiting at most {@code limit}. Never waits for a thread that has already died.
     */
    default void stop(Duration limit) throws InterruptedException {
    }
}
