package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

/**
 * The real {@code redis-cli} against the server. These tests fail, not skip, when redis-cli is
 * missing ({@link RedisCli#binary}). With its output not a terminal, redis-cli prints raw replies.
 */
class RedisCliTest {

    private static String out(TestServer t, String... args) throws Exception {
        RedisCli.Run r = RedisCli.run(t, args);
        assertEquals(0, r.exit(), "exit status; stderr: " + r.err());
        assertEquals("", r.err());
        return r.text();
    }

    @Test
    void supportedCommandsOneProcessEach() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("PONG\n", out(t, "PING"));
            assertEquals("hello world\n", out(t, "ECHO", "hello world"));
            assertEquals("OK\n", out(t, "SET", "k", "v"));
            assertEquals("v\n", out(t, "GET", "k"));
            assertEquals("2\n", out(t, "EXISTS", "k", "k", "missing"));
            assertEquals("1\n", out(t, "DEL", "k", "missing"));
            assertEquals("\n", out(t, "GET", "k"), "nil prints as an empty line in raw mode");
            assertEquals("(nil)\n", out(t, "--no-raw", "GET", "k"));
            assertEquals("OK\n", out(t, "QUIT"));
        }
    }

    @Test
    void errorsArePrintedAndTheConnectionStaysUsable() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("(error) ERR unknown command 'DECRBY', with args beginning with: 'k' '1' \n",
                    out(t, "--no-raw", "DECRBY", "k", "1"));
            assertEquals("(error) ERR wrong number of arguments for 'get' command\n", out(t, "--no-raw", "GET"));
            assertEquals("(error) ERR SET option KEEPTTL is not supported\n",
                    out(t, "--no-raw", "SET", "k", "v", "KEEPTTL"));
        }
    }

    /** ADR-009: expiry commands from redis-cli, with the executor's clock frozen and moved by the test. */
    @Test
    void expiryCommands() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            assertEquals("OK\n", out(t, "SET", "k", "v", "EX", "100"));
            assertEquals("100\n", out(t, "TTL", "k"));
            assertEquals("100000\n", out(t, "PTTL", "k"));
            assertEquals("1\n", out(t, "PERSIST", "k"));
            assertEquals("-1\n", out(t, "TTL", "k"));
            assertEquals("1\n", out(t, "PEXPIRE", "k", "1500"));
            assertEquals("2\n", out(t, "TTL", "k"), "1,500 ms rounds to 2 s, as in Redis");
            assertEquals("(nil)\n", out(t, "--no-raw", "SET", "k", "w", "NX"));
            t.clock.advance(1_501);
            assertEquals("(nil)\n", out(t, "--no-raw", "GET", "k"));
            assertEquals("-2\n", out(t, "TTL", "k"));
            assertEquals("OK\n", out(t, "SET", "k", "w", "NX", "PX", "10"));
            assertEquals("0\n", out(t, "EXPIRE", "missing", "10"));
            assertEquals("(error) ERR invalid expire time in 'set' command\n", out(t, "--no-raw", "SET", "k", "v", "EX", "0"));
        }
    }

    /** ADR-009, sections 6 and 7: counters and MGET from redis-cli, as it prints them. */
    @Test
    void countersAndMget() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("1\n", out(t, "INCR", "n"));
            assertEquals("-9\n", out(t, "INCRBY", "n", "-10"));
            assertEquals("-10\n", out(t, "DECR", "n"));
            assertEquals("OK\n", out(t, "SET", "big", "9223372036854775807"));
            assertEquals("(error) ERR increment or decrement would overflow\n", out(t, "--no-raw", "INCR", "big"));
            assertEquals("(error) ERR value is not an integer or out of range\n", out(t, "--no-raw", "INCRBY", "n", "+1"));
            assertEquals("1) \"-10\"\n2) (nil)\n3) \"9223372036854775807\"\n",
                    out(t, "--no-raw", "MGET", "n", "missing", "big"));
            assertEquals("-10\n\n9223372036854775807\n", out(t, "MGET", "n", "missing", "big"), "raw mode: nil is an empty line");
        }
    }

    /** ADR-009, section 7: MSET from redis-cli, its repeated key and its arity error, as redis-cli prints them. */
    @Test
    void mset() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("OK\n", out(t, "MSET", "x", "1", "y", "2", "x", "3"));
            assertEquals("1) \"3\"\n2) \"2\"\n3) \"3\"\n", out(t, "--no-raw", "MGET", "x", "y", "x"));
            assertEquals("(error) ERR wrong number of arguments for 'mset' command\n", out(t, "--no-raw", "MSET", "x"));
        }
    }

    /** ADR-010, section 5: lists from redis-cli, as it prints them. */
    @Test
    void lists() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("3\n", out(t, "RPUSH", "l", "a", "b", "c"));
            assertEquals("5\n", out(t, "LPUSH", "l", "y", "x"));
            assertEquals("1) \"x\"\n2) \"y\"\n3) \"a\"\n4) \"b\"\n5) \"c\"\n", out(t, "--no-raw", "LRANGE", "l", "0", "-1"));
            assertEquals("b\nc\n", out(t, "LRANGE", "l", "-2", "-1"));
            assertEquals("(empty array)\n", out(t, "--no-raw", "LRANGE", "l", "9", "10"));
            assertEquals("x\n", out(t, "LPOP", "l"));
            assertEquals("1) \"c\"\n2) \"b\"\n", out(t, "--no-raw", "RPOP", "l", "2"));
            assertEquals("2\n", out(t, "LLEN", "l"));
            assertEquals("(nil)\n", out(t, "--no-raw", "LPOP", "missing"));
            assertEquals("(nil)\n", out(t, "--no-raw", "LPOP", "missing", "2"));
            assertEquals("(error) WRONGTYPE Operation against a key holding the wrong kind of value\n", out(t, "--no-raw", "GET", "l"));
            assertEquals("(error) ERR value is out of range, must be positive\n", out(t, "--no-raw", "LPOP", "l", "-1"));
        }
    }

    /** ADR-010, section 5: hashes from redis-cli. One field where the order would show. */
    @Test
    void hashes() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("2\n", out(t, "HSET", "h", "a", "1", "b", "2"));
            assertEquals("0\n", out(t, "HSET", "h", "a", "9"));
            assertEquals("9\n", out(t, "HGET", "h", "a"));
            assertEquals("(nil)\n", out(t, "--no-raw", "HGET", "h", "none"));
            assertEquals("1\n", out(t, "HDEL", "h", "b", "b", "none"));
            assertEquals("1) \"a\"\n2) \"9\"\n", out(t, "--no-raw", "HGETALL", "h"));
            assertEquals("1\n", out(t, "HLEN", "h"));
            assertEquals("(empty array)\n", out(t, "--no-raw", "HGETALL", "missing"));
            assertEquals("(error) WRONGTYPE Operation against a key holding the wrong kind of value\n", out(t, "--no-raw", "LLEN", "h"));
            assertEquals("(error) ERR wrong number of arguments for 'hset' command\n", out(t, "--no-raw", "HSET", "h", "a", "1", "b"));
        }
    }

    /** {@code printf ... | redis-cli}: commands from standard input, one per line, answered in order. */
    @Test
    void pipedInput() throws Exception {
        try (TestServer t = new TestServer()) {
            RedisCli.Run r = RedisCli.shell(t, "printf 'SET a 1\\nSET b \"two words\"\\nGET a\\nGET b\\nEXISTS a b c\\nDEL a\\nGET a\\nPING\\n' | $CLI");
            assertEquals(0, r.exit(), r.err());
            assertEquals("OK\nOK\n1\ntwo words\n2\n1\n\nPONG\n", r.text());
        }
    }

    /** A larger piped batch: every reply arrives, in order. */
    @Test
    void pipedInputOfAThousandCommands() throws Exception {
        try (TestServer t = new TestServer()) {
            RedisCli.Run r = RedisCli.shell(t, "i=0; while [ $i -lt 500 ]; do printf 'SET k%d v%d\\nGET k%d\\n' $i $i $i; i=$((i+1)); done | $CLI");
            assertEquals(0, r.exit(), r.err());
            StringBuilder expected = new StringBuilder();
            for (int i = 0; i < 500; i++) {
                expected.append("OK\nv").append(i).append('\n');
            }
            assertEquals(expected.toString(), r.text());
        }
    }

    /** Every byte value survives a round trip in both directions: -x reads the value from stdin. */
    @Test
    void binarySafeValues() throws Exception {
        byte[] value = new byte[256 + 4];
        for (int i = 0; i < 256; i++) {
            value[i] = (byte) i;
        }
        value[256] = '\r';
        value[257] = '\n';
        value[258] = 0;
        value[259] = '\r';
        try (TestServer t = new TestServer()) {
            RedisCli.Run set = RedisCli.run(t, value, "-x", "SET", "bin");
            assertEquals("OK\n", set.text(), set.err());
            try (RespClient c = t.client()) {
                c.send("GET", "bin");
                ByteArrayOutputStream expected = new ByteArrayOutputStream();
                expected.write(("$" + value.length + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                expected.write(value);
                expected.write("\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                assertEquals(expected.toString(java.nio.charset.StandardCharsets.ISO_8859_1), c.readText(), "stored exactly");
            }
            RedisCli.Run get = RedisCli.run(t, "GET", "bin");
            byte[] printed = get.out();
            byte[] withNewline = java.util.Arrays.copyOf(value, value.length + 1);
            withNewline[value.length] = '\n';
            assertArrayEquals(withNewline, printed, "raw output is the value's bytes and a newline");
            try (RespClient c = t.client()) {
                c.sendRaw(RespClient.command("SET".getBytes(), "small".getBytes(), new byte[] {0, 1, (byte) 0xff, 'a', '"', '\n'}));
                assertEquals("+OK\r\n", c.readText());
            }
            assertEquals("\"\\x00\\x01\\xffa\\\"\\n\"\n", out(t, "--no-raw", "GET", "small"), "redis-cli's quoted form");
        }
    }

    @Test
    void aMissingRedisCliFailsTheTestInsteadOfSkippingIt() {
        AssertionError e = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                () -> RedisCli.find("/nonexistent/redis-cli", "/nonexistent", java.util.List.of(java.nio.file.Path.of("/nonexistent/2"))));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().startsWith("redis-cli not found"), e.getMessage());
    }
}
