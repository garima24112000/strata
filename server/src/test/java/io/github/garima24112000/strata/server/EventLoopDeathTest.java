package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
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
}
