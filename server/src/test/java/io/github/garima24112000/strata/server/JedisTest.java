package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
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

    /** ADR-009: Jedis's expiry calls, with the executor's clock frozen and moved by the test. */
    @Test
    void expiryCommands() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            t.clock.freeze();
            assertEquals("OK", j.set("k", "v", redis.clients.jedis.params.SetParams.setParams().ex(100)));
            assertEquals(100L, j.ttl("k"));
            assertEquals(100_000L, j.pttl("k"));
            assertEquals(1L, j.persist("k"));
            assertEquals(-1L, j.ttl("k"));
            assertEquals(0L, j.persist("k"));
            assertEquals(1L, j.expire("k", 10));
            assertEquals(1L, j.pexpire("k", 20_000));
            assertEquals(20_000L, j.pttl("k"));
            assertNull(j.set("k", "w", redis.clients.jedis.params.SetParams.setParams().nx()));
            assertEquals("OK", j.set("k", "w", redis.clients.jedis.params.SetParams.setParams().xx().px(5)));
            t.clock.advance(6);
            assertNull(j.get("k"));
            assertEquals(-2L, j.ttl("k"));
            assertEquals(0L, j.expire("k", 10));
        }
    }

    /** ADR-009, sections 6 and 7: Jedis's counter calls and mget, and their errors as Jedis exceptions. */
    @Test
    void countersAndMget() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            t.clock.freeze();
            assertEquals(1L, j.incr("n"));
            assertEquals(0L, j.decr("n"));
            assertEquals(-7L, j.incrBy("n", -7));
            assertEquals("OK", j.set("t", "5", redis.clients.jedis.params.SetParams.setParams().ex(100)));
            assertEquals(6L, j.incr("t"));
            assertEquals(100L, j.ttl("t"), "the TTL is kept");
            assertEquals(java.util.Arrays.asList("-7", null, "6", "-7"), j.mget("n", "missing", "t", "n"));
            j.set("max", Long.toString(Long.MAX_VALUE));
            redis.clients.jedis.exceptions.JedisDataException overflow = org.junit.jupiter.api.Assertions.assertThrows(
                    redis.clients.jedis.exceptions.JedisDataException.class, () -> j.incr("max"));
            assertEquals("ERR increment or decrement would overflow", overflow.getMessage());
            j.set("s", "abc");
            redis.clients.jedis.exceptions.JedisDataException notInteger = org.junit.jupiter.api.Assertions.assertThrows(
                    redis.clients.jedis.exceptions.JedisDataException.class, () -> j.incrBy("s", 1));
            assertEquals("ERR value is not an integer or out of range", notInteger.getMessage());
            assertEquals("abc", j.get("s"), "the connection is still usable and nothing changed");
        }
    }

    /** ADR-009, section 7: Jedis's mset, a repeated key, the TTL cleared, and the arity error. */
    @Test
    void msetAndMget() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            t.clock.freeze();
            assertEquals("OK", j.set("a", "0", redis.clients.jedis.params.SetParams.setParams().ex(100)));
            assertEquals("OK", j.mset("a", "1", "b", "2", "a", "3"));
            assertEquals(java.util.Arrays.asList("3", "2", null), j.mget("a", "b", "c"));
            assertEquals(-1L, j.ttl("a"), "MSET clears the TTL");
            redis.clients.jedis.exceptions.JedisDataException arity = org.junit.jupiter.api.Assertions.assertThrows(
                    redis.clients.jedis.exceptions.JedisDataException.class, () -> j.sendCommand(redis.clients.jedis.Protocol.Command.MSET, "a", "1", "b")); // j.mset checks pairs itself
            assertEquals("ERR wrong number of arguments for 'mset' command", arity.getMessage());
            assertEquals("3", j.get("a"), "the connection is still usable and nothing changed");
        }
    }

    /** ADR-010, section 5: Jedis's list calls, their reply shapes, and WRONGTYPE as a Jedis exception. */
    @Test
    void lists() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            assertEquals(3L, j.rpush("l", "a", "b", "c"));
            assertEquals(5L, j.lpush("l", "y", "x"));
            assertEquals(java.util.List.of("x", "y", "a", "b", "c"), j.lrange("l", 0, -1));
            assertEquals(java.util.List.of(), j.lrange("l", 3, 1));
            assertEquals("x", j.lpop("l"));
            assertEquals("c", j.rpop("l"));
            assertEquals(java.util.List.of("b", "a"), j.rpop("l", 2));
            assertEquals(1L, j.llen("l"));
            assertEquals(java.util.List.of("y"), j.lpop("l", 10));
            assertEquals(false, j.exists("l"), "the pop that empties a list deletes the key");
            assertNull(j.lpop("l"));
            assertNull(j.lpop("l", 2), "a null array");
            j.rpush("l", "a");
            redis.clients.jedis.exceptions.JedisDataException wrong = org.junit.jupiter.api.Assertions.assertThrows(
                    redis.clients.jedis.exceptions.JedisDataException.class, () -> j.get("l"));
            assertEquals("WRONGTYPE Operation against a key holding the wrong kind of value", wrong.getMessage());
            assertEquals(1L, j.llen("l"), "the connection is still usable");
        }
    }

    /** ADR-010, section 5: Jedis's hash calls. */
    @Test
    void hashes() throws Exception {
        try (TestServer t = new TestServer(); Jedis j = jedis(t)) {
            assertEquals(2L, j.hset("h", java.util.Map.of("a", "1", "b", "2")));
            assertEquals(1L, j.hset("h", "c", "3"));
            assertEquals(0L, j.hset("h", "a", "9"));
            assertEquals(java.util.Map.of("a", "9", "b", "2", "c", "3"), j.hgetAll("h"));
            assertEquals("9", j.hget("h", "a"));
            assertNull(j.hget("h", "none"));
            assertEquals(2L, j.hdel("h", "b", "c", "none"));
            assertEquals(1L, j.hlen("h"));
            assertEquals(1L, j.hdel("h", "a"));
            assertEquals(false, j.exists("h"), "the last field takes the key with it");
            assertEquals(java.util.Map.of(), j.hgetAll("h"));
            j.set("s", "v");
            redis.clients.jedis.exceptions.JedisDataException wrong = org.junit.jupiter.api.Assertions.assertThrows(
                    redis.clients.jedis.exceptions.JedisDataException.class, () -> j.hget("s", "a"));
            assertEquals("WRONGTYPE Operation against a key holding the wrong kind of value", wrong.getMessage());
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

    /**
     * Jedis reads a pipeline's replies only at sync(), after sending every command. If the server
     * stops reading at the output limit while Jedis still has requests to send (more than the
     * socket buffers hold), both wait and the stall rule closes the connection (compatibility.md,
     * Connection limits). Here: 200,000 GETs of a 1 KiB value, about 5 MB of requests and 200 MiB
     * of counted replies, with a 16 KiB client send buffer so that the kernel cannot take every
     * request before the server stops reading. A pipeline whose requests fit in the socket buffers is not affected
     * ({@link #pipelineOfManyCommands}).
     */
    @Test
    @org.junit.jupiter.api.Timeout(value = 60, unit = java.util.concurrent.TimeUnit.SECONDS)
    void aPipelineStillSendingWhenItsRepliesExceedTheOutputLimitIsClosedByTheStallRule() throws Exception {
        ServerConfig config = ServerConfig.defaults().withStallTime(java.time.Duration.ofSeconds(1));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            // A 16 KiB send buffer: the 5 MB of requests cannot all be absorbed by the kernel, so
            // Jedis is still sending when the server stops reading (journal, step 2.4).
            java.net.InetSocketAddress address = t.server.address();
            redis.clients.jedis.JedisSocketFactory smallSendBuffer = () -> {
                try {
                    java.net.Socket socket = new java.net.Socket();
                    socket.setSendBufferSize(16 << 10);
                    socket.connect(address, 10_000);
                    socket.setSoTimeout(10_000);
                    return socket;
                } catch (IOException e) {
                    throw new redis.clients.jedis.exceptions.JedisConnectionException(e);
                }
            };
            Jedis j = new Jedis(smallSendBuffer, redis.clients.jedis.DefaultJedisClientConfig.builder().socketTimeoutMillis(10_000).build());
            try {
                j.set("v".getBytes(), new byte[1 << 10]);
                Pipeline p = j.pipelined();
                Exception e = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> {
                    for (int i = 0; i < 200_000; i++) {
                        p.get("v".getBytes());
                    }
                    p.sync();
                });
                assertTrue(e instanceof redis.clients.jedis.exceptions.JedisConnectionException, e.toString());
                assertTrue(t.log.contains("stall rule"), "closed by the stall rule");
            } finally {
                try {
                    j.close();
                } catch (redis.clients.jedis.exceptions.JedisConnectionException expected) {
                    // the server closed the connection
                }
            }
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
