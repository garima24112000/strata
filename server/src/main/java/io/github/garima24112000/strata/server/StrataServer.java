package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.CommandExecutor;
import io.github.garima24112000.strata.engine.CommitStage;
import io.github.garima24112000.strata.engine.EngineInfo;
import io.github.garima24112000.strata.engine.ExecutorSettings;
import io.github.garima24112000.strata.engine.StartState;
import io.github.garima24112000.strata.engine.StoreView;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The server (ADR-002): an acceptor platform thread, one executor, shared {@link Credits}, and a
 * {@link ConnectionLayer} that reads and writes the connections (ADR-001). Nothing here depends on
 * which connection layer runs.
 */
public final class StrataServer implements AutoCloseable {
    private static final byte[] TOO_MANY = "-ERR max number of clients reached\r\n".getBytes(StandardCharsets.US_ASCII);

    final ServerConfig config;
    final ServerLog log;
    final Credits credits;
    final CommandExecutor executor;
    final ReplyObserver observer;
    private final ConnectionLayer layer;
    private final Consumer<Throwable> onFatal;
    private final ServerSocketChannel listener;
    private final Acceptor acceptor;
    private final ConcurrentHashMap<Long, Connection> connections = new ConcurrentHashMap<>();
    private final AtomicLong connectionIds = new AtomicLong();
    private final AtomicBoolean stopStarted = new AtomicBoolean();
    private final AtomicBoolean fatalSeen = new AtomicBoolean();
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();
    private final long startedNanos = System.nanoTime();
    private final int port;
    private final CommitStage stage;
    private volatile boolean shuttingDown;
    private volatile boolean executorStopped;

    private StrataServer(ServerConfig config, CommitStage stage, StartState start, ExecutorSettings settings, ServerLog log,
            Consumer<Throwable> onFatal, ReplyObserver observer) throws IOException {
        this.config = config;
        this.log = log;
        this.onFatal = onFatal;
        this.observer = observer;
        this.stage = stage;
        this.layer = config.connectionLayer() == ServerConfig.Layer.EVENT_LOOP ? new EventLoop(this) : ThreadConnection.LAYER;
        this.credits = new Credits(config.inboxSlots(), config.pendingWriteBytes(), config.maxConnections());
        this.executor = new CommandExecutor(stage, this::fatal, settings.withInfo(
                (command, engine) -> InfoReport.render(command.sections(), facts(), engine)), start);
        this.listener = ServerSocketChannel.open();
        try {
            listener.bind(new InetSocketAddress(config.bind(), config.port()), 511);
        } catch (IOException e) {
            listener.close();
            throw e;
        }
        if (!config.bind().isLoopbackAddress()) {
            log.warn("listening on " + config.bind().getHostAddress() + ", beyond this machine: Strata has no "
                    + "authentication and no TLS, so anyone who can reach this address can read and change every key");
        }
        this.port = address().getPort();
        executor.start();
        layer.start();
        this.acceptor = new Acceptor(listener::accept, this::accepted, log, new RealClock(), this::fatal);
    }

    /** Binds, starts the executor and the acceptor. */
    public static StrataServer start(ServerConfig config, CommitStage stage, ServerLog log, Consumer<Throwable> onFatal)
            throws IOException {
        return start(config, stage, log, onFatal, ReplyObserver.NONE);
    }

    public static StrataServer start(ServerConfig config, CommitStage stage, ServerLog log, Consumer<Throwable> onFatal,
            ReplyObserver observer) throws IOException {
        return start(config, stage, executorSettings(log), log, onFatal, observer);
    }

    /**
     * As above with the executor's clock and expiry settings (ADR-009). Production uses
     * {@link #executorSettings}: the system clock, warnings to this server's log.
     */
    public static StrataServer start(ServerConfig config, CommitStage stage, ExecutorSettings settings, ServerLog log,
            Consumer<Throwable> onFatal, ReplyObserver observer) throws IOException {
        return start(config, stage, StartState.empty(), settings, log, onFatal, observer);
    }

    /** As above, from recovered state: {@code stage} expects the record after {@code start.lastSeq()} first. */
    public static StrataServer start(ServerConfig config, CommitStage stage, StartState start, ExecutorSettings settings,
            ServerLog log, Consumer<Throwable> onFatal, ReplyObserver observer) throws IOException {
        StrataServer server = new StrataServer(config, stage, start, settings, log, onFatal, observer);
        server.startAcceptor();
        return server;
    }

    /** The production executor settings: the system clock; clock jumps are logged as warnings. */
    public static ExecutorSettings executorSettings(ServerLog log) {
        return ExecutorSettings.defaults().withLog(log::warn);
    }

    private Thread acceptorRunner;

    private void startAcceptor() {
        acceptorRunner = Thread.ofPlatform().name("strata-acceptor").start(acceptor);
    }

    /** The address the server listens on (with the port chosen when the configured port is 0). */
    public InetSocketAddress address() {
        try {
            return (InetSocketAddress) listener.getLocalAddress();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The server's part of {@code INFO}. Called on the executor thread; {@code snapshot} and {@code logInfo} only take a short lock. */
    private InfoReport.ServerFacts facts() {
        return new InfoReport.ServerFacts(config, port, stage.logInfo(), (System.nanoTime() - startedNanos) / 1_000_000_000L,
                credits.snapshot().connections(), connectionIds.get());
    }

    /** The connection layer (tests). */
    ConnectionLayer layer() {
        return layer;
    }

    boolean isShuttingDown() {
        return shuttingDown;
    }

    boolean isExecutorStopped() {
        return executorStopped;
    }

    public Credits.Snapshot creditSnapshot() {
        return credits.snapshot();
    }

    /** Waits until every credit is back and no connection is registered; false on timeout. */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        return credits.awaitIdle(timeout);
    }

    /** Completes when the server has stopped, after {@link #close} or a fatal error. */
    public CompletableFuture<Void> terminated() {
        return terminated;
    }

    /** Runs {@code task} on the executor after every command admitted so far (tests and the manual server). */
    public <T> T view(Function<StoreView, T> task, Duration limit) {
        try {
            return executor.call(task).get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("executor task failed", e);
        }
    }

    /** The open connections (tests). */
    List<Connection> connections() {
        return List.copyOf(connections.values());
    }

    // ---- acceptor

    private void accepted(SocketChannel channel) {
        if (shuttingDown) {
            closeQuietly(channel);
            return;
        }
        if (!credits.tryAcquireConnection()) {
            try {
                channel.write(ByteBuffer.wrap(TOO_MANY));
            } catch (IOException e) {
                // the client is gone anyway
            }
            closeQuietly(channel);
            log.warn("refused a connection: " + config.maxConnections() + " connections are open");
            return;
        }
        Connection c;
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            if (config.socketSendBuffer() > 0) {
                channel.setOption(StandardSocketOptions.SO_SNDBUF, config.socketSendBuffer());
            }
            c = layer.open(connectionIds.incrementAndGet(), channel, this);
        } catch (IOException e) {
            closeQuietly(channel);
            credits.releaseConnection();
            credits.deregister();
            return;
        }
        connections.put(c.id, c);
        c.start();
        if (shuttingDown) {
            c.stopAdmitting();
        }
    }

    void deregister(Connection c) {
        connections.remove(c.id);
        credits.deregister();
    }

    private static void closeQuietly(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            // nothing to do
        }
    }

    // ---- shutdown (ADR-002, section 6)

    /**
     * (a) Stop the acceptor and wake the readers; (b) to (d) {@link CommandExecutor#close}: execute
     * everything admitted, close the commit stage while its reports are applied, check, stop;
     * (e) writers flush, sockets close. All within the shutdown timeout.
     */
    @Override
    public void close() {
        if (!stopStarted.compareAndSet(false, true)) {
            terminated.join();
            return;
        }
        long deadline = System.nanoTime() + config.shutdownTimeout().toNanos();
        shuttingDown = true;
        try {
            // (a)
            acceptor.stop();
            closeListener();
            joinQuietly(acceptorRunner, remaining(deadline));
            credits.close();
            for (Connection c : connections.values()) {
                c.stopAdmitting();
            }
            for (Connection c : connections.values()) {
                c.awaitAdmissionStopped(remaining(deadline));
            }
            // (b) to (d)
            try {
                executor.close(remaining(deadline));
            } catch (IllegalStateException e) {
                log.error("the executor did not stop cleanly", e);
            }
            executorStopped = true;
            // (e)
            for (Connection c : connections.values()) {
                c.wake();
            }
            if (!credits.awaitIdle(remaining(deadline))) {
                for (Connection c : connections.values()) {
                    c.close("shutdown timeout: unsent replies are dropped");
                }
                if (!credits.awaitIdle(Duration.ofSeconds(2))) {
                    log.warn("shutdown: connections still registered: " + credits.snapshot());
                }
            }
            layer.stop(Duration.ofSeconds(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            terminated.complete(null);
        }
    }

    /**
     * The executor died, or a connection thread found a bug: the server stops at once (ADR-002,
     * section 1). Called on any thread; never blocks it.
     */
    void fatal(Throwable cause) {
        if (!fatalSeen.compareAndSet(false, true)) {
            return;
        }
        log.error("fatal error; the server stops", cause);
        Thread.ofPlatform().name("strata-fatal-stop").start(() -> {
            if (stopStarted.compareAndSet(false, true)) {
                shuttingDown = true;
                acceptor.stop();
                closeListener();
                credits.close();
                for (Connection c : connections.values()) {
                    c.close("the server stopped after a fatal error");
                }
                try {
                    executor.close(Duration.ofSeconds(5));
                } catch (IllegalStateException e) {
                    log.error("the executor did not stop", e);
                }
                executorStopped = true;
                for (Connection c : connections.values()) {
                    c.wake();
                }
                try {
                    layer.stop(Duration.ofSeconds(2));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                terminated.complete(null);
            }
            try {
                onFatal.accept(cause);
            } catch (RuntimeException ignored) {
                // stopping anyway
            }
        });
    }

    private void closeListener() {
        try {
            listener.close();
        } catch (IOException e) {
            log.warn("error while closing the listening socket: " + e.getMessage());
        }
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
    }

    private static void joinQuietly(Thread t, Duration limit) throws InterruptedException {
        if (t != null) {
            t.join(limit);
        }
    }

    /** Real time; a pause ends early when the acceptor thread is unparked at shutdown. */
    private final class RealClock implements Acceptor.Clock {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void pause(long nanos) {
            long end = System.nanoTime() + nanos;
            long left;
            while (!shuttingDown && (left = end - System.nanoTime()) > 0) {
                LockSupport.parkNanos(this, left);
            }
        }
    }
}
