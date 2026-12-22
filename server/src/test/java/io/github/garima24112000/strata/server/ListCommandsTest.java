package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-010, section 5 over sockets, on both connection layers: the exact bytes of every list reply,
 * the errors (each leaves the connection usable), and the write credit of pushes and pops.
 */
class ListCommandsTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;
    private static final long ELEMENT = 48;

    private static final String WRONG_TYPE = "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";
    private static final String NOT_POSITIVE = "-ERR value is out of range, must be positive\r\n";
    private static final String NOT_AN_INTEGER = "-ERR value is not an integer or out of range\r\n";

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

    private static String bulk(String s) {
        return "$" + s.length() + "\r\n" + s + "\r\n";
    }

    private static String array(String... elements) {
        StringBuilder b = new StringBuilder("*" + elements.length + "\r\n");
        for (String e : elements) {
            b.append(bulk(e));
        }
        return b.toString();
    }

    @Test
    void repliesHaveRedissShapes() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("RPUSH", "l", "a", "b", "c"), ":3\r\n",
                    c("lpush", "l", "y", "x"), ":5\r\n",
                    c("LRANGE", "l", "0", "-1"), array("x", "y", "a", "b", "c"),
                    c("LRANGE", "l", "-2", "100"), array("b", "c"),
                    c("LRANGE", "l", "4", "2"), "*0\r\n",
                    c("LRANGE", "absent", "0", "-1"), "*0\r\n",
                    c("LLEN", "l"), ":5\r\n",
                    c("LLEN", "absent"), ":0\r\n",
                    c("LPOP", "l"), bulk("x"),
                    c("RPOP", "l", "2"), array("c", "b"),
                    c("LPOP", "l", "0"), "*0\r\n",
                    c("LPOP", "absent"), "$-1\r\n",
                    c("RPOP", "absent", "3"), "*-1\r\n",
                    c("LPOP", "absent", "0"), "*-1\r\n",
                    c("EXPIRE", "l", "100"), ":1\r\n",
                    c("RPUSH", "l", ""), ":3\r\n",
                    c("TTL", "l"), ":100\r\n",
                    c("PERSIST", "l"), ":1\r\n",
                    c("LPOP", "l", "9223372036854775807"), array("y", "a", ""),
                    c("EXISTS", "l"), ":0\r\n");
        }
    }

    @Test
    void errorsChangeNothingAndKeepTheConnectionUsable() throws Exception {
        try (TestServer t = new TestServer()) {
            List<Object> script = new ArrayList<>(List.of(
                    c("RPUSH", "l", "a"), ":1\r\n",
                    c("SET", "s", "v"), "+OK\r\n",
                    c("GET", "l"), WRONG_TYPE,
                    c("INCR", "l"), WRONG_TYPE,
                    c("INCRBY", "l", "x"), NOT_AN_INTEGER,
                    c("LPUSH", "s", "a"), WRONG_TYPE,
                    c("RPOP", "s"), WRONG_TYPE,
                    c("LPOP", "s", "0"), WRONG_TYPE,
                    c("LPOP", "s", "-1"), NOT_POSITIVE,
                    c("LRANGE", "s", "0", "-1"), WRONG_TYPE,
                    c("LRANGE", "s", "x", "0"), NOT_AN_INTEGER,
                    c("LRANGE", "l", "0", "01"), NOT_AN_INTEGER,
                    c("LLEN", "s"), WRONG_TYPE,
                    c("MGET", "s", "l"), "*2\r\n$1\r\nv\r\n$-1\r\n",
                    c("LPUSH", "l"), "-ERR wrong number of arguments for 'lpush' command\r\n",
                    c("RPUSH"), "-ERR wrong number of arguments for 'rpush' command\r\n"));
            script.addAll(List.of(
                    c("LPOP", "l", "1", "2"), "-ERR wrong number of arguments for 'lpop' command\r\n",
                    c("RPOP"), "-ERR wrong number of arguments for 'rpop' command\r\n",
                    c("LRANGE", "l", "0"), "-ERR wrong number of arguments for 'lrange' command\r\n",
                    c("LLEN", "l", "l"), "-ERR wrong number of arguments for 'llen' command\r\n"));
            for (String count : CounterCommandsTest.NOT_INTEGERS) {
                script.add(c("LPOP", "l", count));
                script.add(NOT_POSITIVE);
            }
            script.addAll(List.of(c("LRANGE", "l", "0", "-1"), array("a"), c("GET", "s"), bulk("v")));
            check(t, script.toArray());
        }
    }

    /** One reply far longer than any buffer, and one element longer than the output buffer. */
    @Test
    void longListsAndLongElementsAreStreamed() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            String[] push = new String[2 + 100_000];
            push[0] = "RPUSH";
            push[1] = "l";
            String[] elements = new String[100_000];
            for (int i = 0; i < elements.length; i++) {
                push[2 + i] = elements[i] = "e" + i;
            }
            c.send(push);
            assertEquals(":100000\r\n", c.readText());
            c.send("LRANGE", "l", "0", "-1");
            assertEquals(array(elements), c.readText());
            String big = "x".repeat(1 << 20);
            c.send("LPUSH", "l", big);
            assertEquals(":100001\r\n", c.readText());
            c.send("LRANGE", "l", "0", "1");
            assertEquals(array(big, "e0"), c.readText());
            c.send("LPOP", "l", "2");
            assertEquals(array(big, "e0"), c.readText());
        }
    }

    /**
     * ADR-010, section 6 (planted T18): an inline {@code RPUSH l a} is 10 request bytes and stages
     * 43. The credit taken covers what is staged, so the credit in use is exactly the staged bytes,
     * and nothing returns more than it took. The same for pops and for a list's expiry.
     */
    @Test
    void anInlinePushNeverReturnsMoreThanItTook() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            StringBuilder inline = new StringBuilder();
            long staged = 0;
            for (int i = 0; i < 100; i++) {
                String key = "l" + (100 + i);
                inline.append("RPUSH ").append(key).append(" a b\n");
                staged += WRITE + KEY + key.length() + 41 + 2 * ELEMENT + 2;
                inline.append("LPOP ").append(key).append('\n');
                inline.append("PEXPIRE ").append(key).append(" 100000000\n");
                inline.append("PERSIST ").append(key).append('\n');
                staged += 3 * (WRITE + KEY + key.length() + 33);
                inline.append("RPOP ").append(key).append('\n'); // the last element: a delete
                staged += WRITE + KEY + key.length();
            }
            c.sendRaw(inline.toString());
            TestServer.await("500 commands executed, or the server stopped",
                    () -> !t.fatals.isEmpty() || t.view(v -> v.lastAssigned()) == 500L);
            assertEquals(List.of(), t.fatals, "a return above the take stops the server");
            long expected = staged;
            TestServer.await("pending-write credit equals the staged bytes",
                    () -> t.server.creditSnapshot().pendingWriteInUse() == expected);
            t.stage.releaseAll();
            List<String> replies = c.readTexts(500);
            assertEquals(List.of(":2\r\n", bulk("a"), ":1\r\n", ":1\r\n", bulk("b")), replies.subList(495, 500));
            TestServer.await("every inbox slot and pending-write byte came back", () -> {
                Credits.Snapshot s = t.server.creditSnapshot();
                return s.inboxInUse() == 0 && s.pendingWriteInUse() == 0;
            });
            assertEquals(List.of(), t.fatals, "a return above the take stops the server");
        }
    }
}
