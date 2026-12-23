package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * After a bug has ended the event loop's thread, nothing waits for it (ADR-001, section 5): a
 * connection's stopAdmitting, awaitAdmissionStopped and close, the layer's stop, and the server's
 * close all return at once. The event loop only; it chooses its layer itself.
 */
@Tag("layer-independent") // runs once, against the event loop
class EventLoopDeathTest {

    @Test
    void afterTheLoopDiedShutdownDoesNotWaitForIt() throws Exception {
        ReplyObserver throwing = (id, command, reply) -> {
            if (command instanceof io.github.garima24112000.strata.engine.Command.Echo) {
                throw new LayerBugTest.Planted();
            }
        };
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running(), throwing,
                ServerConfig.Layer.EVENT_LOOP)) {
            t.expectFatal();
            RespClient other = t.client();
            other.send("PING");
            assertTrue(other.readText().equals("+PONG\r\n"));
            Connection conn = t.onlyConnection();
            EventLoop loop = (EventLoop) t.server.layer();
            RespClient c = t.client();
            c.send("ECHO", "x");
            TestServer.await("the loop thread has exited", loop::exited);
            Duration limit = Duration.ofSeconds(10);
            long start = System.nanoTime();
            conn.stopAdmitting();
            conn.awaitAdmissionStopped(limit);
            conn.close("closed by the test after the loop died");
            loop.stop(limit);
            t.server.close();
            t.server.terminated().get(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            long took = System.nanoTime() - start;
            assertTrue(took < 2_000_000_000L, "nothing waited for the dead loop (took " + took / 1_000_000 + " ms)");
            // The fatal callback comes after terminated() completes (in production it exits the JVM).
            TestServer.await("the fatal error reported", () -> !t.fatals.isEmpty());
            assertTrue(t.fatals.size() == 1 && t.fatals.get(0) instanceof LayerBugTest.Planted, t.fatals.toString());
            assertTrue(other.atEnd() && c.atEnd(), "the loop closed its connections as it died");
        }
    }

    /**
     * The loop dies while {@code close()} is already stopping the server, so {@code close()} and not the
     * fatal error's own thread does the shutdown. It must not wait for connections that only the dead loop
     * could have freed. The order is forced: the bug is thrown once {@code close()} has begun (journal, step 5.5).
     */
    @Test
    void closeDoesNotWaitForALoopThatDiesDuringIt() throws Exception {
        AtomicReference<TestServer> server = new AtomicReference<>();
        CompletableFuture<Long> took = new CompletableFuture<>();
        ReplyObserver throwing = (id, command, reply) -> {
            StrataServer s = server.get().server;
            Thread.ofPlatform().name("test-close").start(() -> {
                long start = System.nanoTime();
                s.close();
                took.complete(System.nanoTime() - start);
            });
            TestServer.await("close() has begun", s::isShuttingDown);
            throw new LayerBugTest.Planted();
        };
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running(), throwing,
                ServerConfig.Layer.EVENT_LOOP)) {
            server.set(t);
            t.expectFatal();
            RespClient c = t.client();
            c.send("PING");
            long nanos = took.get(20, TimeUnit.SECONDS);
            assertTrue(nanos < 2_000_000_000L, "close() waited for the dead loop (took " + nanos / 1_000_000 + " ms)");
            TestServer.await("the fatal error reported", () -> !t.fatals.isEmpty());
            assertTrue(t.fatals.size() == 1 && t.fatals.get(0) instanceof LayerBugTest.Planted, t.fatals.toString());
            assertTrue(c.atEnd(), "the loop closed its connection as it died");
        }
    }
}
