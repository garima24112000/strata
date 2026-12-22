package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 6 over sockets, on both connection layers: {@code INCR}, {@code DECR},
 * {@code INCRBY}, their errors (each leaves the connection usable), the TTL kept, and the write
 * credit of a counter whose value grows.
 */
class CounterCommandsTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;

    /** The strings ADR-009, section 5 lists, sent as an increment: rejected by the codec. */
    static final List<String> NOT_INTEGERS = List.of("007", " 1", "1 ", "+1", "-0", "", "-", "1e3", "0x10", "1.0", "1\n",
            "9223372036854775808", "-9223372036854775809");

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
    void countersCountAndKeepTheTtl() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("INCR", "a"), ":1\r\n",
                    c("decr", "b"), ":-1\r\n",
                    c("IncrBy", "c", "7"), ":7\r\n",
                    c("GET", "c"), "$1\r\n7\r\n",
                    c("SET", "n", "5", "EX", "100"), "+OK\r\n",
                    c("INCR", "n"), ":6\r\n",
                    c("TTL", "n"), ":100\r\n",
                    c("INCRBY", "n", "-10"), ":-4\r\n",
                    c("PTTL", "n"), ":100000\r\n",
                    c("GET", "n"), "$2\r\n-4\r\n",
                    c("TTL", "a"), ":-1\r\n",
                    c("INCRBY", "z", "-9223372036854775808"), ":-9223372036854775808\r\n",
                    c("INCRBY", "y", "9223372036854775807"), ":9223372036854775807\r\n");
        }
    }

    @Test
    void errorsChangeNothingAndKeepTheConnectionUsable() throws Exception {
        try (TestServer t = new TestServer()) {
            check(t,
                    c("SET", "big", "9223372036854775807"), "+OK\r\n",
                    c("INCR", "big"), "-ERR increment or decrement would overflow\r\n",
                    c("INCRBY", "big", "1"), "-ERR increment or decrement would overflow\r\n",
                    c("GET", "big"), "$19\r\n9223372036854775807\r\n",
                    c("SET", "small", "-9223372036854775808"), "+OK\r\n",
                    c("DECR", "small"), "-ERR increment or decrement would overflow\r\n",
                    c("SET", "m", "-1"), "+OK\r\n",
                    c("INCRBY", "m", "-9223372036854775808"), "-ERR increment or decrement would overflow\r\n",
                    c("SET", "s", "007"), "+OK\r\n",
                    c("INCR", "s"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "l", "12345678901234567890123"), "+OK\r\n",
                    c("INCR", "l"), "-ERR value is not an integer or out of range\r\n",
                    c("GET", "s"), "$3\r\n007\r\n",
                    c("INCR"), "-ERR wrong number of arguments for 'incr' command\r\n",
                    c("INCR", "a", "b"), "-ERR wrong number of arguments for 'incr' command\r\n",
                    c("DECR"), "-ERR wrong number of arguments for 'decr' command\r\n",
                    c("INCRBY", "a"), "-ERR wrong number of arguments for 'incrby' command\r\n",
                    c("INCRBY", "a", "1", "2"), "-ERR wrong number of arguments for 'incrby' command\r\n",
                    c("INCRBY", "s", "x"), "-ERR value is not an integer or out of range\r\n",
                    c("PING"), "+PONG\r\n");
        }
    }

    /** ADR-009, section 5: an increment argument is a strict integer, checked before the stored value. */
    @Test
    void incrementArgumentsAreStrictIntegers() throws Exception {
        try (TestServer t = new TestServer()) {
            List<Object> script = new ArrayList<>();
            for (String text : NOT_INTEGERS) {
                script.add(c("INCRBY", "absent", text));
                script.add("-ERR value is not an integer or out of range\r\n");
            }
            script.add(c("EXISTS", "absent"));
            script.add(":0\r\n");
            script.add(c("INCRBY", "absent", "0"));
            script.add(":0\r\n");
            script.add(c("INCRBY", "absent", "-10"));
            script.add(":-10\r\n");
            check(t, script.toArray());
        }
    }

    /**
     * ADR-009, section 6 (planted E16): an inline {@code INCR k} is 7 request bytes, but storing
     * 1000000000000000000 stages 20. The credit taken covers what it stages, so the pending-write
     * credit in use is exactly the staged bytes, and nothing returns more than it took.
     */
    @Test
    void anIncrementThatGrowsItsValueNeverReturnsMoreThanItTook() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            StringBuilder inline = new StringBuilder();
            long staged = 0;
            for (int i = 0; i < 100; i++) {
                String key = "c" + i;
                inline.append("SET ").append(key).append(" 999999999999999999\n"); // 18 digits
                inline.append("INCR ").append(key).append('\n'); // 1000000000000000000: 19 digits
                staged += 2 * (WRITE + KEY) + (key.length() + 18) + (key.length() + 19);
            }
            c.sendRaw(inline.toString());
            TestServer.await("200 commands executed", () -> t.view(v -> v.lastAssigned()) == 200L);
            long expected = staged;
            TestServer.await("pending-write credit equals the staged bytes",
                    () -> t.server.creditSnapshot().pendingWriteInUse() == expected);
            t.stage.releaseAll();
            List<String> replies = c.readTexts(200);
            assertEquals(":1000000000000000000\r\n", replies.get(199));
            TestServer.await("every inbox slot and pending-write byte came back", () -> {
                Credits.Snapshot s = t.server.creditSnapshot();
                return s.inboxInUse() == 0 && s.pendingWriteInUse() == 0;
            });
            assertEquals(List.of(), t.fatals, "a return above the take stops the server");
        }
    }
}
