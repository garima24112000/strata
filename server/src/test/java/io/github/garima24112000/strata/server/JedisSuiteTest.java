/*
 * The test methods below are adapted from Jedis 7.5.3 (https://github.com/redis/jedis), whose licence is:
 *
 * MIT License
 *
 * Copyright (c) 2021-2023, Redis, inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.args.ExpiryOption;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.util.SafeEncoder;

/**
 * Jedis's own tests of the commands Strata supports, ported by name (ADR-010, section 8). They cannot run
 * as they are: they call {@code FLUSHALL} first and need Jedis's test environment. Here each test has a
 * server of its own. Changed: where Jedis's test sets up its keys with {@code HMSET} or {@code SETEX}, which Strata does
 * not have, this one uses {@code HSET} or {@code SET ... EX}; an {@code EXPIRE} option is asserted to be refused.
 */
class JedisSuiteTest {
    private static final int expireSeconds = 2;

    private final byte[] bfoo = {0x01, 0x02, 0x03, 0x04};
    private final byte[] bfoo1 = {0x01, 0x02, 0x03, 0x04, 0x0A};
    private final byte[] bfoo2 = {0x01, 0x02, 0x03, 0x04, 0x0B};
    private final byte[] bfoo3 = {0x01, 0x02, 0x03, 0x04, 0x0C};
    private final byte[] bbar = {0x05, 0x06, 0x07, 0x08};
    private final byte[] bbar1 = {0x05, 0x06, 0x07, 0x08, 0x0A};
    private final byte[] bbar2 = {0x05, 0x06, 0x07, 0x08, 0x0B};
    private final byte[] bbar3 = {0x05, 0x06, 0x07, 0x08, 0x0C};
    private final byte[] bcar = {0x09, 0x0A, 0x0B, 0x0C};
    private final byte[] bfoobar = {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
    private final byte[] bA = {0x0A};
    private final byte[] bB = {0x0B};
    private final byte[] bC = {0x0C};

    private TestServer server;
    private Jedis jedis;

    @BeforeEach
    void setUp() throws IOException {
        server = new TestServer();
        jedis = new Jedis(server.server.address().getHostString(), server.server.address().getPort());
    }

    @AfterEach
    void tearDown() throws Exception {
        jedis.close();
        server.close();
    }

    private static void assertByteArrayListEquals(List<byte[]> expected, List<byte[]> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), actual.get(i));
        }
    }

    private static void assertRefused(String command, org.junit.jupiter.api.function.Executable call) {
        assertEquals("ERR " + command + " is not supported", assertThrows(JedisDataException.class, call).getMessage());
    }

    // ---- AllKindOfValuesCommandsTest

    @Test
    void ping() {
        String status = jedis.ping();
        assertEquals("PONG", status);
    }

    @Test
    void pingWithMessage() {
        String argument = "message";
        assertEquals(argument, jedis.ping(argument));

        assertArrayEquals(bfoobar, jedis.ping(bfoobar));
    }

    @Test
    void exists() {
        String status = jedis.set("foo", "bar");
        assertEquals("OK", status);

        status = jedis.set(bfoo, bbar);
        assertEquals("OK", status);

        assertTrue(jedis.exists("foo"));

        assertTrue(jedis.exists(bfoo));

        assertEquals(1L, jedis.del("foo"));

        assertEquals(1L, jedis.del(bfoo));

        assertFalse(jedis.exists("foo"));

        assertFalse(jedis.exists(bfoo));
    }

    @Test
    void existsMany() {
        String status = jedis.set("foo1", "bar1");
        assertEquals("OK", status);

        status = jedis.set("foo2", "bar2");
        assertEquals("OK", status);

        assertEquals(2L, jedis.exists("foo1", "foo2"));

        assertEquals(1L, jedis.del("foo1"));

        assertEquals(1L, jedis.exists("foo1", "foo2"));
    }

    @Test
    void del() {
        jedis.set("foo1", "bar1");
        jedis.set("foo2", "bar2");
        jedis.set("foo3", "bar3");

        assertEquals(3L, jedis.del("foo1", "foo2", "foo3"));

        assertFalse(jedis.exists("foo1"));
        assertFalse(jedis.exists("foo2"));
        assertFalse(jedis.exists("foo3"));

        jedis.set("foo1", "bar1");

        assertEquals(1L, jedis.del("foo1", "foo2"));

        assertEquals(0L, jedis.del("foo1", "foo2"));

        // Binary ...
        jedis.set(bfoo1, bbar1);
        jedis.set(bfoo2, bbar2);
        jedis.set(bfoo3, bbar3);

        assertEquals(3L, jedis.del(bfoo1, bfoo2, bfoo3));

        assertFalse(jedis.exists(bfoo1));
        assertFalse(jedis.exists(bfoo2));
        assertFalse(jedis.exists(bfoo3));

        jedis.set(bfoo1, bbar1);

        assertEquals(1, jedis.del(bfoo1, bfoo2));

        assertEquals(0, jedis.del(bfoo1, bfoo2));
    }

    @Test
    void dbSize() {
        assertEquals(0, jedis.dbSize());

        jedis.set("foo", "bar");
        assertEquals(1, jedis.dbSize());

        // Binary
        jedis.set(bfoo, bbar);
        assertEquals(2, jedis.dbSize());
    }

    @Test
    void expire() {
        assertEquals(0, jedis.expire("foo", 20L));

        jedis.set("foo", "bar");
        assertEquals(1, jedis.expire("foo", 20L));
        assertRefused("EXPIRE option NX", () -> jedis.expire("foo", 20L, ExpiryOption.NX));

        // Binary
        assertEquals(0, jedis.expire(bfoo, 20L));

        jedis.set(bfoo, bbar);
        assertEquals(1, jedis.expire(bfoo, 20L));
        assertRefused("EXPIRE option NX", () -> jedis.expire(bfoo, 20L, ExpiryOption.NX));
    }

    @Test
    void ttl() {
        assertEquals(-2, jedis.ttl("foo"));

        jedis.set("foo", "bar");
        assertEquals(-1, jedis.ttl("foo"));

        jedis.expire("foo", 20);
        long ttl = jedis.ttl("foo");
        assertTrue(ttl >= 0 && ttl <= 20);

        // Binary
        assertEquals(-2, jedis.ttl(bfoo));

        jedis.set(bfoo, bbar);
        assertEquals(-1, jedis.ttl(bfoo));

        jedis.expire(bfoo, 20);
        long bttl = jedis.ttl(bfoo);
        assertTrue(bttl >= 0 && bttl <= 20);
    }

    @Test
    void echo() {
        String result = jedis.echo("hello world");
        assertEquals("hello world", result);

        // Binary
        byte[] bresult = jedis.echo(SafeEncoder.encode("hello world"));
        assertArrayEquals(SafeEncoder.encode("hello world"), bresult);
    }

    @Test
    void pexpire() {
        assertEquals(0, jedis.pexpire("foo", 10000));

        jedis.set("foo1", "bar1");
        assertEquals(1, jedis.pexpire("foo1", 10000));

        jedis.set("foo2", "bar2");
        assertEquals(1, jedis.pexpire("foo2", 200000000000L));
        assertRefused("PEXPIRE option NX", () -> jedis.pexpire("foo2", 10000000, ExpiryOption.NX));
        assertRefused("PEXPIRE option XX", () -> jedis.pexpire("foo2", 10000000, ExpiryOption.XX));
        assertRefused("PEXPIRE option GT", () -> jedis.pexpire("foo2", 10000, ExpiryOption.GT));
        assertRefused("PEXPIRE option LT", () -> jedis.pexpire("foo2", 10000, ExpiryOption.LT));

        long pttl = jedis.pttl("foo2");
        assertTrue(pttl > 100L);

        // Binary
        assertEquals(0, jedis.pexpire(bfoo, 10000));

        jedis.set(bfoo, bbar);
        assertEquals(1, jedis.pexpire(bfoo, 10000));
        assertRefused("PEXPIRE option NX", () -> jedis.pexpire(bfoo, 10000, ExpiryOption.NX));
    }

    @Test
    void pttl() {
        assertEquals(-2, jedis.pttl("foo"));

        jedis.set("foo", "bar");
        assertEquals(-1, jedis.pttl("foo"));

        jedis.pexpire("foo", 20000);
        long pttl = jedis.pttl("foo");
        assertTrue(pttl >= 0 && pttl <= 20000);

        // Binary
        assertEquals(-2, jedis.pttl(bfoo));

        jedis.set(bfoo, bbar);
        assertEquals(-1, jedis.pttl(bfoo));

        jedis.pexpire(bfoo, 20000);
        pttl = jedis.pttl(bfoo);
        assertTrue(pttl >= 0 && pttl <= 20000);
    }

    @Test
    void setNxExAndGet() {
        assertEquals("OK", jedis.set("hello", "world", SetParams.setParams().nx().ex(expireSeconds)));
        assertEquals("world", jedis.get("hello"));

        assertNull(jedis.set("hello", "bar", SetParams.setParams().nx().ex(expireSeconds)));
        assertEquals("world", jedis.get("hello"));

        long ttl = jedis.ttl("hello");
        assertTrue(ttl > 0 && ttl <= expireSeconds);

        // binary
        byte[] bworld = { 0x77, 0x6F, 0x72, 0x6C, 0x64 };
        byte[] bhello = { 0x68, 0x65, 0x6C, 0x6C, 0x6F };

        assertEquals("OK", jedis.set(bworld, bhello, SetParams.setParams().nx().ex(expireSeconds)));
        assertArrayEquals(bhello, jedis.get(bworld));

        assertNull(jedis.set(bworld, bbar, SetParams.setParams().nx().ex(expireSeconds)));
        assertArrayEquals(bhello, jedis.get(bworld));

        long bttl = jedis.ttl(bworld);
        assertTrue(bttl > 0 && bttl <= expireSeconds);
    }

    @Test
    void persist() {
        jedis.set("foo", "bar", SetParams.setParams().ex(60 * 60));
        assertTrue(jedis.ttl("foo") > 0);
        assertEquals(1, jedis.persist("foo"));
        assertEquals(-1, jedis.ttl("foo"));

        // Binary
        jedis.set(bfoo, bbar, SetParams.setParams().ex(60 * 60));
        assertTrue(jedis.ttl(bfoo) > 0);
        assertEquals(1, jedis.persist(bfoo));
        assertEquals(-1, jedis.ttl(bfoo));
    }

    // ---- StringValuesCommandsTest

    @Test
    void setAndGet() {
        String status = jedis.set("foo", "bar");
        assertEquals("OK", status);

        String value = jedis.get("foo");
        assertEquals("bar", value);

        assertNull(jedis.get("bar"));
    }

    @Test
    void mget() {
        List<String> values = jedis.mget("foo", "bar");
        List<String> expected = new ArrayList<String>();
        expected.add(null);
        expected.add(null);

        assertEquals(expected, values);

        jedis.set("foo", "bar");

        expected = new ArrayList<String>();
        expected.add("bar");
        expected.add(null);
        values = jedis.mget("foo", "bar");

        assertEquals(expected, values);

        jedis.set("bar", "foo");

        expected = new ArrayList<String>();
        expected.add("bar");
        expected.add("foo");
        values = jedis.mget("foo", "bar");

        assertEquals(expected, values);
    }

    @Test
    void mset() {
        String status = jedis.mset("foo", "bar", "bar", "foo");
        assertEquals("OK", status);
        assertEquals("bar", jedis.get("foo"));
        assertEquals("foo", jedis.get("bar"));
    }

    @Test
    void incr() {
        assertEquals(1, jedis.incr("foo"));
        assertEquals(2, jedis.incr("foo"));
    }

    @Test
    void incrWrongValue() {
        jedis.set("foo", "bar");
        assertThrows(JedisDataException.class, () -> jedis.incr("foo"));
    }

    @Test
    void incrBy() {
        assertEquals(2, jedis.incrBy("foo", 2));
        assertEquals(5, jedis.incrBy("foo", 3));
    }

    @Test
    void incrByWrongValue() {
        jedis.set("foo", "bar");
        assertThrows(JedisDataException.class, () -> jedis.incrBy("foo", 2));
    }

    @Test
    void decrWrongValue() {
        jedis.set("foo", "bar");
        assertThrows(JedisDataException.class, () -> jedis.decr("foo"));
    }

    @Test
    void decr() {
        assertEquals(-1, jedis.decr("foo"));
        assertEquals(-2, jedis.decr("foo"));
    }

    @Test
    void incrLargeNumbers() {
        assertEquals(1, jedis.incr("foo"));
        assertEquals(1L + Integer.MAX_VALUE, jedis.incrBy("foo", Integer.MAX_VALUE));
    }

    @Test
    void incrReallyLargeNumbers() {
        jedis.set("foo", Long.toString(Long.MAX_VALUE));
        assertThrows(JedisDataException.class, () -> jedis.incr("foo"));
    }

    // ---- ListCommandsTest

    @Test
    void rpush() {
        assertEquals(1, jedis.rpush("foo", "bar"));
        assertEquals(2, jedis.rpush("foo", "foo"));
        assertEquals(4, jedis.rpush("foo", "bar", "foo"));

        // Binary
        assertEquals(1, jedis.rpush(bfoo, bbar));
        assertEquals(2, jedis.rpush(bfoo, bfoo));
        assertEquals(4, jedis.rpush(bfoo, bbar, bfoo));
    }

    @Test
    void lpush() {
        assertEquals(1, jedis.lpush("foo", "bar"));
        assertEquals(2, jedis.lpush("foo", "foo"));
        assertEquals(4, jedis.lpush("foo", "bar", "foo"));

        // Binary
        assertEquals(1, jedis.lpush(bfoo, bbar));
        assertEquals(2, jedis.lpush(bfoo, bfoo));
        assertEquals(4, jedis.lpush(bfoo, bbar, bfoo));
    }

    @Test
    void llen() {
        assertEquals(0, jedis.llen("foo"));
        jedis.lpush("foo", "bar");
        jedis.lpush("foo", "car");
        assertEquals(2, jedis.llen("foo"));

        // Binary
        assertEquals(0, jedis.llen(bfoo));
        jedis.lpush(bfoo, bbar);
        jedis.lpush(bfoo, bcar);
        assertEquals(2, jedis.llen(bfoo));

    }

    @Test
    void llenNotOnList() {
        try {
            jedis.set("foo", "bar");
            jedis.llen("foo");
            fail("JedisDataException expected");
        } catch (final JedisDataException e) {
        }

        // Binary
        try {
            jedis.set(bfoo, bbar);
            jedis.llen(bfoo);
            fail("JedisDataException expected");
        } catch (final JedisDataException e) {
        }
    }

    @Test
    void lrange() {
        jedis.rpush("foo", "a");
        jedis.rpush("foo", "b");
        jedis.rpush("foo", "c");

        List<String> expected = new ArrayList<String>();
        expected.add("a");
        expected.add("b");
        expected.add("c");

        List<String> range = jedis.lrange("foo", 0, 2);
        assertEquals(expected, range);

        range = jedis.lrange("foo", 0, 20);
        assertEquals(expected, range);

        expected = new ArrayList<String>();
        expected.add("b");
        expected.add("c");

        range = jedis.lrange("foo", 1, 2);
        assertEquals(expected, range);

        range = jedis.lrange("foo", 2, 1);
        assertEquals(Collections.<String> emptyList(), range);

        // Binary
        jedis.rpush(bfoo, bA);
        jedis.rpush(bfoo, bB);
        jedis.rpush(bfoo, bC);

        List<byte[]> bexpected = new ArrayList<byte[]>();
        bexpected.add(bA);
        bexpected.add(bB);
        bexpected.add(bC);

        List<byte[]> brange = jedis.lrange(bfoo, 0, 2);
        assertByteArrayListEquals(bexpected, brange);

        brange = jedis.lrange(bfoo, 0, 20);
        assertByteArrayListEquals(bexpected, brange);

        bexpected = new ArrayList<byte[]>();
        bexpected.add(bB);
        bexpected.add(bC);

        brange = jedis.lrange(bfoo, 1, 2);
        assertByteArrayListEquals(bexpected, brange);

        brange = jedis.lrange(bfoo, 2, 1);
        assertByteArrayListEquals(Collections.<byte[]> emptyList(), brange);
    }

    @Test
    void lpop() {

        assertNull(jedis.lpop("foo"));
        assertNull(jedis.lpop("foo", 0));

        jedis.rpush("foo", "a");
        jedis.rpush("foo", "b");
        jedis.rpush("foo", "c");

        assertEquals("a", jedis.lpop("foo"));
        assertEquals(Arrays.asList("b", "c"), jedis.lpop("foo", 10));

        assertNull(jedis.lpop("foo"));
        assertNull(jedis.lpop("foo", 1));

        // Binary

        assertNull(jedis.lpop(bfoo));
        assertNull(jedis.lpop(bfoo, 0));

        jedis.rpush(bfoo, bA);
        jedis.rpush(bfoo, bB);
        jedis.rpush(bfoo, bC);

        assertArrayEquals(bA, jedis.lpop(bfoo));
        assertByteArrayListEquals(Arrays.asList(bB, bC), jedis.lpop(bfoo, 10));

        assertNull(jedis.lpop(bfoo));
        assertNull(jedis.lpop(bfoo, 1));

    }

    @Test
    void rpop() {

        assertNull(jedis.rpop("foo"));
        assertNull(jedis.rpop("foo", 0));

        jedis.rpush("foo", "a");
        jedis.rpush("foo", "b");
        jedis.rpush("foo", "c");

        assertEquals("c", jedis.rpop("foo"));
        assertEquals(Arrays.asList("b", "a"), jedis.rpop("foo", 10));

        assertNull(jedis.rpop("foo"));
        assertNull(jedis.rpop("foo", 1));

        // Binary

        assertNull(jedis.rpop(bfoo));
        assertNull(jedis.rpop(bfoo, 0));

        jedis.rpush(bfoo, bA);
        jedis.rpush(bfoo, bB);
        jedis.rpush(bfoo, bC);

        assertArrayEquals(bC, jedis.rpop(bfoo));
        assertByteArrayListEquals(Arrays.asList(bB, bA), jedis.rpop(bfoo, 10));

        assertNull(jedis.rpop(bfoo));
        assertNull(jedis.rpop(bfoo, 1));

    }

    // ---- HashesCommandsTest

    @Test
    void hset() {
        assertEquals(1, jedis.hset("foo", "bar", "car"));
        assertEquals(0, jedis.hset("foo", "bar", "foo"));

        // Binary
        assertEquals(1, jedis.hset(bfoo, bbar, bcar));
        assertEquals(0, jedis.hset(bfoo, bbar, bfoo));
    }

    @Test
    void hget() {
        jedis.hset("foo", "bar", "car");
        assertNull(jedis.hget("bar", "foo"));
        assertNull(jedis.hget("foo", "car"));
        assertEquals("car", jedis.hget("foo", "bar"));

        // Binary
        jedis.hset(bfoo, bbar, bcar);
        assertNull(jedis.hget(bbar, bfoo));
        assertNull(jedis.hget(bfoo, bcar));
        assertArrayEquals(bcar, jedis.hget(bfoo, bbar));
    }

    @Test
    void hsetVariadic() {
        Map<String, String> hash = new HashMap<String, String>();
        hash.put("bar", "car");
        hash.put("car", "bar");
        assertEquals(2, jedis.hset("foo", hash));
        assertEquals("car", jedis.hget("foo", "bar"));
        assertEquals("bar", jedis.hget("foo", "car"));

        // Binary
        Map<byte[], byte[]> bhash = new HashMap<byte[], byte[]>();
        bhash.put(bbar, bcar);
        bhash.put(bcar, bbar);
        assertEquals(2, jedis.hset(bfoo, bhash));
        assertArrayEquals(bcar, jedis.hget(bfoo, bbar));
        assertArrayEquals(bbar, jedis.hget(bfoo, bcar));
    }

    @Test
    void hdel() {
        Map<String, String> hash = new HashMap<>();
        hash.put("bar", "car");
        hash.put("car", "bar");
        jedis.hset("foo", hash);

        assertEquals(0, jedis.hdel("bar", "foo"));
        assertEquals(0, jedis.hdel("foo", "foo"));
        assertEquals(1, jedis.hdel("foo", "bar"));
        assertNull(jedis.hget("foo", "bar"));

        // Binary
        Map<byte[], byte[]> bhash = new HashMap<>();
        bhash.put(bbar, bcar);
        bhash.put(bcar, bbar);
        jedis.hset(bfoo, bhash);

        assertEquals(0, jedis.hdel(bbar, bfoo));
        assertEquals(0, jedis.hdel(bfoo, bfoo));
        assertEquals(1, jedis.hdel(bfoo, bbar));
        assertNull(jedis.hget(bfoo, bbar));

        // Deleting multiple fields returns the right value.
        jedis.hset("foo", hash);
        assertEquals(2, jedis.hdel("foo", "bar", "car", "dne"));

        jedis.hset(bfoo, bhash);
        assertEquals(2, jedis.hdel(bfoo, bbar, bcar, bbar1));
    }

    @Test
    void hlen() {
        Map<String, String> hash = new HashMap<String, String>();
        hash.put("bar", "car");
        hash.put("car", "bar");
        jedis.hset("foo", hash);

        assertEquals(0, jedis.hlen("bar"));
        assertEquals(2, jedis.hlen("foo"));

        // Binary
        Map<byte[], byte[]> bhash = new HashMap<byte[], byte[]>();
        bhash.put(bbar, bcar);
        bhash.put(bcar, bbar);
        jedis.hset(bfoo, bhash);

        assertEquals(0, jedis.hlen(bbar));
        assertEquals(2, jedis.hlen(bfoo));
    }

    @Test
    void hgetAll() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("bar", "car");
        h.put("car", "bar");
        jedis.hset("foo", h);

        Map<String, String> hash = jedis.hgetAll("foo");
        assertEquals(2, hash.size());
        assertEquals("car", hash.get("bar"));
        assertEquals("bar", hash.get("car"));

        // Binary
        Map<byte[], byte[]> bh = new HashMap<byte[], byte[]>();
        bh.put(bbar, bcar);
        bh.put(bcar, bbar);
        jedis.hset(bfoo, bh);
        Map<byte[], byte[]> bhash = jedis.hgetAll(bfoo);

        assertEquals(2, bhash.size());
        assertArrayEquals(bcar, bhash.get(bbar));
        assertArrayEquals(bbar, bhash.get(bcar));
    }

    @Test
    void hgetAllPipeline() {
        Map<byte[], byte[]> bh = new HashMap<byte[], byte[]>();
        bh.put(bbar, bcar);
        bh.put(bcar, bbar);
        jedis.hset(bfoo, bh);
        Pipeline pipeline = jedis.pipelined();
        Response<Map<byte[], byte[]>> bhashResponse = pipeline.hgetAll(bfoo);
        pipeline.sync();
        Map<byte[], byte[]> bhash = bhashResponse.get();

        assertEquals(2, bhash.size());
        assertArrayEquals(bcar, bhash.get(bbar));
        assertArrayEquals(bbar, bhash.get(bcar));
    }

    // ---- ControlCommandsTest

    @Test
    void info() {
        String info = jedis.info();
        assertNotNull(info);
        info = jedis.info("server");
        assertNotNull(info);
    }

    // ---- not in Jedis's tests

    @Test
    void infoHasNoRedisVersionAndReadsAsRedisInfoDoes() {
        jedis.set("foo", "bar");
        String info = jedis.info("keyspace");
        assertEquals("# Keyspace\r\ndb0:keys=1,expires=0\r\n", info);
        assertFalse(jedis.info().contains("redis_version"));
    }

    /** Jedis 7 has no quit() of its own; the command still works, and the server closes the connection. */
    @Test
    void quit() {
        ProtocolCommand quit = () -> SafeEncoder.encode("QUIT");
        assertEquals("OK", SafeEncoder.encodeObject(jedis.sendCommand(quit)));
        assertThrows(JedisConnectionException.class, () -> jedis.ping());
    }
}
