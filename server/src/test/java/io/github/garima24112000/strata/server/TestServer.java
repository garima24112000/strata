package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.CommitStage;
import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.ManualClock;
import io.github.garima24112000.strata.engine.StoreView;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * A server on a free port of 127.0.0.1 for one test, with a controllable commit stage. Closing it
 * is the credit check every server test ends with: the clients are closed, the stage commits what
 * it still holds, and then every credit must be back at its limit and no connection registered;
 * then the server shuts down, after which the same must hold, and no fatal error may have occurred.
 */
final class TestServer implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);
    /** Set by the Gradle task that runs the suite: see {@link #taskLayer()}. */
    static final String LAYER_PROPERTY = "strata.test.server";

    /**
     * The connection layer a test server uses unless the test names one: {@code threads} in
     * {@code :server:test}, {@code event-loop} in {@code :server:testEventLoop}, so the same tests run
     * against both servers (ADR-001). Each task sets it explicitly, and a missing or unknown value
     * fails: the suite never follows {@code ServerConfig}'s production default, so changing that
     * default cannot change which server a test covers.
     */
    static ServerConfig.Layer taskLayer() {
        String value = System.getProperty(LAYER_PROPERTY);
        if (value == null) {
            throw new IllegalStateException("-D" + LAYER_PROPERTY + " is not set: run the server tests through "
                    + ":server:test (threads) or :server:testEventLoop (event-loop), or name a layer in the test");
        }
        return Main.layer(value);
    }

    /** The closed servers of this JVM and their stages, until they are collected. */
    private static final List<WeakReference<Object>> CLOSED = new CopyOnWriteArrayList<>();

    final StrataServer server;
    final ControllableCommitStage stage;
    final RecordingLog log = new RecordingLog();
    /** The executor's clock (ADR-009): follows the wall clock until a test freezes it. */
    final ManualClock clock = ManualClock.real();
    final List<Throwable> fatals = new CopyOnWriteArrayList<>();
    private final List<RespClient> clients = new ArrayList<>();
    private boolean expectFatal;
    /**
     * A wait of the full limit for every credit to come back already failed in this test. Then
     * {@link #close} checks the credits at once instead of waiting the limit a second time, so the
     * test's own message is not hidden behind its time limit (journal, step 3.3).
     */
    private boolean idleWaitFailed;

    TestServer() throws IOException {
        this(ServerConfig.defaults(), ControllableCommitStage.running());
    }

    TestServer(ServerConfig config, ControllableCommitStage stage) throws IOException {
        this(config, stage, ReplyObserver.NONE);
    }

    TestServer(ServerConfig config, ControllableCommitStage stage, ReplyObserver observer) throws IOException {
        this(config, stage, observer, taskLayer());
    }

    /** With a connection layer chosen by the test, whatever the test task asked for. */
    TestServer(ServerConfig config, ControllableCommitStage stage, ReplyObserver observer, ServerConfig.Layer layer)
            throws IOException {
        this.stage = stage;
        this.server = StrataServer.start(config.withPort(0).withConnectionLayer(layer), (CommitStage) stage,
                StrataServer.executorSettings(log).withClock(clock), log, fatals::add, observer);
        assertEquals(layer == ServerConfig.Layer.EVENT_LOOP, server.layer() instanceof EventLoop,
                "the test server runs the connection layer asked for: " + layer);
    }

    RespClient client() throws IOException {
        RespClient c = new RespClient(server.address());
        clients.add(c);
        return c;
    }

    RespClient client(int receiveBuffer, int sendBuffer) throws IOException {
        RespClient c = new RespClient(server.address(), receiveBuffer, sendBuffer);
        clients.add(c);
        return c;
    }

    RespClient client(int receiveBuffer) throws IOException {
        RespClient c = new RespClient(server.address(), receiveBuffer);
        clients.add(c);
        return c;
    }

    /** Runs {@code task} on the executor after everything admitted so far. */
    <T> T view(Function<StoreView, T> task) {
        return server.view(task, LIMIT);
    }

    /** Waits, without sleeping, until {@code condition} holds; fails after the limit. */
    static void await(String what, BooleanSupplier condition) {
        long end = System.nanoTime() + LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.onSpinWait();
            Thread.yield();
        }
    }

    /**
     * The heap in use after a full collection, once no closed test server is left in it: the first
     * reading of a test that measures growth. Joining a server's threads is not enough. For a moment
     * after {@code Thread.join} returns, the JVM still refers to the ended thread, and through its task
     * to everything the server held (journal, 2026-12-27).
     */
    static long liveHeapWithoutClosedServers() {
        await("every closed test server collected", () -> {
            System.gc();
            CLOSED.removeIf(c -> c.get() == null);
            return CLOSED.isEmpty();
        });
        Runtime r = Runtime.getRuntime();
        System.gc();
        return r.totalMemory() - r.freeMemory();
    }

    /** The one registered connection, waiting until the server has registered it. */
    Connection onlyConnection() {
        await("one connection registered", () -> server.connections().size() == 1);
        return server.connections().get(0);
    }

    /** Commands executed on all connections so far. */
    long executed() {
        return server.connections().stream().mapToLong(c -> c.executed.get()).sum();
    }

    int openConnections() {
        return server.creditSnapshot().connections();
    }

    /**
     * Waits up to the limit until every credit is back and no connection is registered. A test
     * asserts on the result; a failed wait is remembered, so {@link #close} does not wait again.
     */
    boolean awaitIdle() {
        try {
            boolean idle = server.awaitIdle(LIMIT);
            if (!idle) {
                idleWaitFailed = true;
            }
            return idle;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** The test expects the server to stop with a fatal error: the credit check is skipped. */
    void expectFatal() {
        expectFatal = true;
    }

    @Override
    public void close() throws IOException {
        try {
            for (RespClient c : clients) {
                c.close();
            }
            if (!expectFatal) {
                if (stage.failedFrom() == 0) {
                    stage.resume(); // commit whatever is still held, so every reply can be released
                }
                // After a failed wait of the full limit, check at once: the same condition is not
                // waited for twice (the check itself is unchanged).
                boolean idle = idleWaitFailed ? server.creditSnapshot().idle() : awaitIdle();
                assertTrue(idle, "credits back and no connection registered before shutdown: "
                        + server.creditSnapshot());
            }
        } finally {
            server.close();
            CLOSED.add(new WeakReference<>(server));
            CLOSED.add(new WeakReference<>(stage));
        }
        if (!expectFatal) {
            assertTrue(server.creditSnapshot().idle(), "credits after shutdown: " + server.creditSnapshot());
            assertEquals(List.of(), fatals, "fatal errors");
        }
    }
}
