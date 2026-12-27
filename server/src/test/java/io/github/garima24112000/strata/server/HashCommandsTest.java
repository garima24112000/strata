package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * ADR-010, section 5 over sockets, on both connection layers: the exact bytes of every hash reply, the
 * errors, the write credit of HSET and HDEL, and a reply far larger than any buffer. {@code HGETALL}'s order
 * is not defined, so a reply with more than one field is compared as pairs.
 */
class HashCommandsTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;
    private static final long FIELD = 192;

    private static final String WRONG_TYPE = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";

    private static void check(TestServer t, Object... commandsAndReplies) throws Exception {
        RespClient c = t.client();
        List<String[]> commands = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < commandsAndReplies.length; i += 2) {
            commands.add((String[]) commandsAndReplies[i]);
            expected.add((String) commandsAndReplies[i + 1]);
        }
        c.send(commands.toArray(String[][]::new));
        List<String> got = c.readTexts(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), got.get(i), "reply " + i + " to " + String.join(" ", commands.get(i)));
        }
    }

    private static String[] c(String... args) {
        return args;
    }

    @Test
    void repliesHaveRedissShapes() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("HSET", "h", "a", "1", "b", "2"), ":2\r\n",
                    c("hset", "h", "a", "9", "c", "3"), ":1\r\n",
                    c("HSET", "h", "a", "9"), ":0\r\n",
                    c("HGET", "h", "a"), "$1\r\n9\r\n",
                    c("HGET", "h", "none"), "$-1\r\n",
                    c("HGET", "absent", "a"), "$-1\r\n",
                    c("HLEN", "h"), ":3\r\n",
                    c("HLEN", "absent"), ":0\r\n",
                    c("HDEL", "h", "b", "b", "none"), ":1\r\n",
                    c("HDEL", "absent", "a"), ":0\r\n",
                    c("EXPIRE", "h", "100"), ":1\r\n",
                    c("HDEL", "h", "c"), ":1\r\n",
                    c("TTL", "h"), ":100\r\n",
                    c("HGETALL", "h"), "*2\r\n$1\r\na\r\n$1\r\n9\r\n",
                    c("HGETALL", "absent"), "*0\r\n",
                    c("PERSIST", "h"), ":1\r\n",
                    c("HDEL", "h", "a"), ":1\r\n",
                    c("EXISTS", "h"), ":0\r\n");
        }
    }

    @Test
    void errorsChangeNothingAndKeepTheConnectionUsable() throws Exception {
        try (TestServer t = new TestServer()) {
            check(t,
                    c("HSET", "h", "a", "1"), ":1\r\n",
                    c("RPUSH", "l", "x"), ":1\r\n",
                    c("SET", "s", "v"), "+OK\r\n",
                    c("GET", "h"), WRONG_TYPE,
                    c("INCR", "h"), WRONG_TYPE,
                    c("LPUSH", "h", "x"), WRONG_TYPE,
                    c("LRANGE", "h", "0", "-1"), WRONG_TYPE,
                    c("HSET", "s", "a", "1"), WRONG_TYPE,
                    c("HGET", "l", "a"), WRONG_TYPE,
                    c("HDEL", "l", "a"), WRONG_TYPE,
                    c("HGETALL", "s"), WRONG_TYPE,
                    c("HLEN", "l"), WRONG_TYPE,
                    c("MGET", "s", "h"), "*2\r\n$1\r\nv\r\n$-1\r\n",
                    c("HSET", "h", "a"), "-ERR wrong number of arguments for 'hset' command\r\n",
                    c("HSET", "h", "a", "2", "b"), "-ERR wrong number of arguments for 'hset' command\r\n",
                    c("HSET", "h"), "-ERR wrong number of arguments for 'hset' command\r\n",
                    c("HGET", "h"), "-ERR wrong number of arguments for 'hget' command\r\n",
                    c("HGET", "h", "a", "b"), "-ERR wrong number of arguments for 'hget' command\r\n",
                    c("HDEL", "h"), "-ERR wrong number of arguments for 'hdel' command\r\n",
                    c("HGETALL"), "-ERR wrong number of arguments for 'hgetall' command\r\n",
                    c("HLEN", "h", "h"), "-ERR wrong number of arguments for 'hlen' command\r\n",
                    c("HGETALL", "h"), "*2\r\n$1\r\na\r\n$1\r\n1\r\n");
        }
    }

    @Test
    void aHashOfManyFieldsIsReturnedWhole() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            Map<String, String> expected = new TreeMap<>();
            String[] hset = new String[2 + 2 * 100_000];
            hset[0] = "HSET";
            hset[1] = "h";
            for (int i = 0; i < 100_000; i++) {
                hset[2 + 2 * i] = "field" + i;
                hset[3 + 2 * i] = "v" + i;
                expected.put("field" + i, "v" + i);
            }
            c.send(hset);
            assertEquals(":100000\r\n", c.readText());
            c.send("HGETALL", "h");
            String[] lines = c.readText().split("\r\n");
            assertEquals("*200000", lines[0]);
            Map<String, String> got = new TreeMap<>();
            for (int i = 1; i < lines.length; i += 4) {
                got.put(lines[i + 1], lines[i + 3]);
            }
            assertEquals(expected, got);
        }
    }

    /**
     * ADR-010, section 6 (planted T5 and T5L): the reply is 4 fields of 32 MiB. While the client reads it, the
     * live heap stays within 16 MiB of what it was before, so not even half of one value is ever copied.
     */
    @Test
    void aHugeHgetallIsStreamed() throws Exception {
        int size = 32 << 20;
        long limit = 16L << 20;
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            for (int f = 0; f < 4; f++) {
                byte[] value = new byte[size];
                java.util.Arrays.fill(value, (byte) ('a' + f));
                c.sendRaw(RespClient.command("HSET".getBytes(), "h".getBytes(), ("f" + f).getBytes(), value));
                assertEquals(":1\r\n", c.readText());
            }
            Connection connection = t.onlyConnection();
            long before = TestServer.liveHeapWithoutClosedServers();
            c.send("HGETALL", "h");
            long length = "*8\r\n".length() + 4 * ("$2\r\nf0\r\n".length() + ("$" + size + "\r\n").length() + size + 2L);
            TestServer.await("the whole reply counted as output",
                    () -> connection.credits.snapshot().output() == length + t.server.config.replyOverhead());
            InputStream in = c.socket.getInputStream();
            assertEquals("*8\r\n", new String(in.readNBytes(4)));
            byte[] buf = new byte[1 << 20];
            boolean[] seen = new boolean[4];
            List<Long> during = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String head = new String(in.readNBytes(("$2\r\nf0\r\n$" + size + "\r\n").length()));
                int f = head.charAt(5) - '0';
                assertEquals("$2\r\nf" + f + "\r\n$" + size + "\r\n", head);
                assertTrue(!seen[f], "field f" + f + " twice");
                seen[f] = true;
                for (int left = size; left > 0; ) {
                    int n = in.readNBytes(buf, 0, Math.min(buf.length, left));
                    assertTrue(n > 0, "the connection ended early");
                    for (int b = 0; b < n; b++) {
                        if (buf[b] != 'a' + f) {
                            throw new AssertionError("wrong byte in f" + f);
                        }
                    }
                    if (left > size / 2 && left - n <= size / 2) {
                        during.add(liveHeap()); // half-way through each value
                    }
                    left -= n;
                }
                assertEquals("\r\n", new String(in.readNBytes(2)));
            }
            long growth = during.stream().mapToLong(x -> x - before).max().orElseThrow();
            System.out.println("aHugeHgetallIsStreamed: live heap before " + before + ", during " + during + "; most growth "
                    + growth + " of " + limit + " allowed");
            assertEquals(4, during.size());
            assertTrue(growth <= limit, "the live heap grew by " + growth + " bytes while the reply was written");
            c.send("PING");
            assertEquals("+PONG\r\n", c.readText());
            assertEquals(List.of(), t.fatals);
        }
    }

    private static long liveHeap() {
        Runtime r = Runtime.getRuntime();
        System.gc();
        return r.totalMemory() - r.freeMemory();
    }

    /** ADR-010, section 6: the credit in use is exactly what was staged, for each kind of hash write. */
    @Test
    void anInlineHsetNeverReturnsMoreThanItTook() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            StringBuilder inline = new StringBuilder();
            long staged = 0;
            long header = WRITE + KEY + 4 + 25;
            for (int i = 0; i < 100; i++) {
                String key = "h" + (100 + i);
                inline.append("HSET ").append(key).append(" f 1 g 22 f 3\n"); // f is staged once
                staged += header + 2 * FIELD + 2 + 3;
                inline.append("HDEL ").append(key).append(" f none\n");
                staged += header + FIELD + 1;
                inline.append("PEXPIRE ").append(key).append(" 100000000\n");
                inline.append("PERSIST ").append(key).append('\n');
                staged += 2 * header;
                inline.append("HDEL ").append(key).append(" g\n"); // the last field: a delete
                staged += WRITE + KEY + 4;
            }
            c.sendRaw(inline.toString());
            TestServer.await("500 commands executed, or the server stopped",
                    () -> !t.fatals.isEmpty() || t.view(v -> v.lastAssigned()) == 500L);
            assertEquals(List.of(), t.fatals, "a return above the take stops the server");
            long expected = staged;
            TestServer.await("pending-write credit equals the staged bytes",
                    () -> t.server.creditSnapshot().pendingWriteInUse() == expected);
            t.stage.releaseAll();
            assertEquals(List.of(":2\r\n", ":1\r\n", ":1\r\n", ":1\r\n", ":1\r\n"), c.readTexts(500).subList(495, 500));
            TestServer.await("every inbox slot and pending-write byte came back", () -> {
                Credits.Snapshot s = t.server.creditSnapshot();
                return s.inboxInUse() == 0 && s.pendingWriteInUse() == 0;
            });
            assertEquals(List.of(), t.fatals, "a return above the take stops the server");
        }
    }
}
