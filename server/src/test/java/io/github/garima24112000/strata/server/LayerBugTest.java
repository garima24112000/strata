package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * A bug in the connection layer (an exception that is not an I/O error) stops the server (ADR-002,
 * section 1; ADR-001, option C), and shutdown then completes without waiting for the thread that
 * died. Runs against both servers.
 */
class LayerBugTest {

    static final class Planted extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Planted() {
            super("a bug in the connection layer (planted by the test)");
        }
    }

    @Test
    void aBugInTheConnectionLayerStopsTheServerAndShutdownReturns() throws Exception {
        ReplyObserver throwing = (id, command, reply) -> {
            throw new Planted();
        };
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running(), throwing)) {
            t.expectFatal();
            RespClient c = t.client();
            c.send("PING");
            t.server.terminated().get(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            // The fatal callback comes after terminated() completes (in production it exits the JVM).
            TestServer.await("the fatal error reported", () -> !t.fatals.isEmpty());
            assertEquals(1, t.fatals.size(), "the server stopped, and said why: " + t.fatals);
            assertTrue(t.fatals.get(0) instanceof Planted, t.fatals.toString());
            long start = System.nanoTime();
            t.server.close();
            assertTrue(System.nanoTime() - start < 1_000_000_000L, "close() after the stop returns at once");
            assertTrue(c.atEnd(), "the client's connection is closed");
        }
    }
}
