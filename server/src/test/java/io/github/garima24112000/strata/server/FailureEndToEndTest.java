package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.exceptions.JedisDataException;

/**
 * ADR-003, section 10's two worked timelines through real clients: A is Jedis (a pipelined
 * {@code SET k v2}, {@code GET k}), B is redis-cli ({@code GET k}, reaching the executor after both).
 * Start: committed k = v1 with C = L = 10.
 */
class FailureEndToEndTest {
    private static final String UNCERTAIN_WRITE = "UNCERTAIN persistence failed at seq 11; the outcome of this write is unknown";
    private static final String UNCERTAIN_DEPENDENT = "UNCERTAIN persistence failed at seq 11; this reply depended on a write at or after it";

    private record Started(Jedis setup, Jedis a, Response<String> set, Response<String> get, CompletableFuture<Void> synced,
            Process b) {
    }

    private static Started start(TestServer t) throws Exception {
        // The setup client stays open: TestServer.executed() counts only registered connections.
        Jedis setup = new Jedis(t.server.address().getHostString(), t.server.address().getPort());
        {
            Pipeline p = setup.pipelined();
            for (int i = 1; i < 10; i++) {
                p.set("k", "filler" + i);
            }
            p.set("k", "v1");
            // Jedis sends a pipeline at sync(), which returns only when every reply has arrived.
            CompletableFuture<Void> done = CompletableFuture.runAsync(p::sync, r -> Thread.ofVirtual().start(r));
            TestServer.await("setup executed", () -> t.executed() == 10);
            t.stage.releaseAll();
            done.get(TestServer.LIMIT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(10L, (long) t.view(v -> v.commitPoint()));

        Jedis a = new Jedis(t.server.address().getHostString(), t.server.address().getPort());
        Pipeline p = a.pipelined();
        Response<String> set = p.set("k", "v2");
        Response<String> get = p.get("k");
        CompletableFuture<Void> synced = CompletableFuture.runAsync(p::sync, r -> Thread.ofVirtual().start(r));
        TestServer.await("A's two commands executed", () -> t.executed() == 12);
        Process b = RedisCli.start(t, new byte[0], "--no-raw", "GET", "k");
        TestServer.await("B's GET executed", () -> t.executed() == 13);
        assertEquals(11L, (long) t.view(v -> v.lastAssigned()));
        assertEquals(false, synced.isDone(), "A's replies are held");
        assertEquals(true, b.isAlive(), "B's reply is held");
        return new Started(setup, a, set, get, synced, b);
    }

    @Test
    void timelineA_theCommitSucceeds() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            Started s = start(t);
            try (Jedis setup = s.setup(); Jedis a = s.a()) {
                t.stage.releaseThrough(11);
                s.synced().get(TestServer.LIMIT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("OK", s.set().get());
                assertEquals("v2", s.get().get());
                RedisCli.Run b = RedisCli.finish(s.b());
                assertEquals("\"v2\"\n", b.text(), b.err());
                assertEquals("v2", a.get("k"), "A's next GET reads the committed value");
                assertEquals("v2", setup.get("k"));
            }
        }
    }

    @Test
    void timelineB_theCommitFails() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            Started s = start(t);
            try (Jedis setup = s.setup(); Jedis a = s.a()) {
                t.stage.failNow(); // fails from 11, the lowest seq not committed
                s.synced().get(TestServer.LIMIT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(UNCERTAIN_WRITE, assertThrows(JedisDataException.class, s.set()::get).getMessage());
                assertEquals(UNCERTAIN_DEPENDENT, assertThrows(JedisDataException.class, s.get()::get).getMessage());
                RedisCli.Run b = RedisCli.finish(s.b());
                assertEquals("(error) " + UNCERTAIN_DEPENDENT + "\n", b.text(), b.err());

                RedisCli.Run again = RedisCli.run(t, "--no-raw", "GET", "k"); // B's next GET: the committed value
                assertEquals("\"v1\"\n", again.text(), again.err());
                assertEquals("v1", a.get("k"));
                assertEquals("v1", setup.get("k"));
                JedisDataException readOnly = assertThrows(JedisDataException.class, () -> a.set("k", "v3"));
                assertEquals("READONLY persistence failed at seq 11; no writes are accepted until restart", readOnly.getMessage());
                RedisCli.Run cliWrite = RedisCli.run(t, "--no-raw", "SET", "k", "v3");
                assertEquals("(error) READONLY persistence failed at seq 11; no writes are accepted until restart\n",
                        cliWrite.text(), cliWrite.err());
            }
        }
    }
}
