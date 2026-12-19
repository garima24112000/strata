package io.github.garima24112000.strata.server;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.util.function.Consumer;

/**
 * Accepts connections (ADR-002, section 8). An {@code IOException} from accept (too many open
 * files, an aborted connection) neither stops nor spins the acceptor: it waits 10 ms after the
 * first failure, doubling up to 1 s, back to no wait after a success, and logs at most once per
 * second with the number of failures since the last log. The listening socket being closed means
 * shutdown. Any other exception is a bug and goes to {@code onBug}.
 */
final class Acceptor implements Runnable {
    static final long FIRST_BACKOFF_NANOS = 10_000_000L;
    static final long MAX_BACKOFF_NANOS = 1_000_000_000L;
    static final long LOG_INTERVAL_NANOS = 1_000_000_000L;

    /** Where connections come from; the server's listening socket, or a test's failing source. */
    interface Source {
        SocketChannel accept() throws IOException;
    }

    /** Time and waiting, replaceable in tests so the back-off is checked without real waiting. */
    interface Clock {
        long nanoTime();

        /** Waits about {@code nanos}, or less if the acceptor is stopped. */
        void pause(long nanos) throws InterruptedException;
    }

    private final Source source;
    private final Consumer<SocketChannel> handler;
    private final ServerLog log;
    private final Clock clock;
    private final Consumer<Throwable> onBug;
    private volatile boolean stopped;

    Acceptor(Source source, Consumer<SocketChannel> handler, ServerLog log, Clock clock, Consumer<Throwable> onBug) {
        this.source = source;
        this.handler = handler;
        this.log = log;
        this.clock = clock;
        this.onBug = onBug;
    }

    void stop() {
        stopped = true;
    }

    @Override
    public void run() {
        long backoff = 0;
        long failuresSinceLog = 0;
        long lastLog = 0;
        boolean logged = false;
        try {
            while (!stopped) {
                SocketChannel channel;
                try {
                    channel = source.accept();
                } catch (ClosedChannelException closed) {
                    return; // shutdown (AsynchronousCloseException is one too)
                } catch (IOException e) {
                    if (stopped) {
                        return;
                    }
                    failuresSinceLog++;
                    backoff = backoff == 0 ? FIRST_BACKOFF_NANOS : Math.min(backoff * 2, MAX_BACKOFF_NANOS);
                    long now = clock.nanoTime();
                    if (!logged || now - lastLog >= LOG_INTERVAL_NANOS) {
                        log.warn("accept failed " + failuresSinceLog + " time(s) since the last report: " + e.getMessage()
                                + "; next attempt in " + backoff / 1_000_000 + " ms");
                        failuresSinceLog = 0;
                        lastLog = now;
                        logged = true;
                    }
                    clock.pause(backoff);
                    continue;
                }
                backoff = 0;
                handler.accept(channel);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error bug) {
            onBug.accept(bug);
        }
    }
}
