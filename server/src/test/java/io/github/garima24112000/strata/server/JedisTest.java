package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.List;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;

/** A real Redis client library (Jedis) against the server, with its default settings. */
class JedisTest {

    private static Jedis jedis(TestServer t) {
        return new Jedis(t.server.address().getHostString(), t.server.address().getPort());
    }

    @Test
    void setGetDelExists() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            assertEquals("PONG", j.ping());
            assertNull(j.get("k"));
            assertEquals("OK", j.set("k", "v"));
            assertEquals("v", j.get("k"));
            assertTrue(j.exists("k"));
            assertEquals(2L, j.exists("k", "k", "missing") - 0L);
            assertEquals(1L, j.del("k"));
            assertFalse(j.exists("k"));
            assertEquals(0L, j.del("k"));
            byte[] binary = {0, 1, (byte) 0xff, '\r', '\n', 2};
            assertEquals("OK", j.set("b".getBytes(), binary));
            assertEquals(List.of((byte) 0, (byte) 1, (byte) 0xff, (byte) '\r', (byte) '\n', (byte) 2), boxed(j.get("b".getBytes())));
        }
    }

    @Test
    void pipelineOfManyCommands() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            Pipeline p = j.pipelined();
            for (int i = 0; i < 1_000; i++) {
                p.set("k" + i, "v" + i);
            }
            Response<String> last = p.get("k999");
            Response<Long> exists = p.exists("k0", "k1", "nope");
            Response<Long> deleted = p.del("k0", "k1", "nope");
            p.sync();
            assertEquals("v999", last.get());
            assertEquals(2L, exists.get());
            assertEquals(2L, deleted.get());
            assertNull(j.get("k0"));
        }
    }

    /** The plan's Day 2 check through a client library: a pipelined SET then GET of the same key. */
    @Test
    void pipelinedSetThenGetSeesTheNewValueAfterTheCommit() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused()); Jedis j = jedis(t)) {
            Pipeline p = j.pipelined();
            Response<String> set = p.set("k", "new");
            Response<String> get = p.get("k");
            Thread releaser = Thread.ofVirtual().start(() -> {
                try {
                    t.stage.awaitSubmitted(1, TestServer.LIMIT);
                    TestServer.await("the GET executed", () -> t.executed() >= 2);
                    t.stage.releaseAll();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            p.sync(); // returns only once both replies arrive, which needs the commit
            releaser.join();
            assertEquals("OK", set.get());
            assertEquals("new", get.get());
        }
    }

    private static List<Byte> boxed(byte[] bytes) {
        Byte[] out = new Byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            out[i] = bytes[i];
        }
        return List.of(out);
    }
}
