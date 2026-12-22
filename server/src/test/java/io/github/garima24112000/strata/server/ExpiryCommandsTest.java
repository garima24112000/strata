package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 5 over sockets, on both connection layers: SET options, EXPIRE, PEXPIRE, TTL, PTTL
 * and PERSIST, their errors, and that every error leaves the connection usable. The executor's
 * clock is frozen, so times are exact.
 */
class ExpiryCommandsTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;


    /** Sends each command, pipelined, and checks each reply in order. */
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
    void setOptions() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("SET", "k", "v", "EX", "100"), "+OK\r\n",
                    c("TTL", "k"), ":100\r\n",
                    c("PTTL", "k"), ":100000\r\n",
                    c("SET", "k", "v2"), "+OK\r\n",
                    c("TTL", "k"), ":-1\r\n",
                    c("set", "k", "v3", "nx"), "$-1\r\n",
                    c("SET", "absent", "v", "XX"), "$-1\r\n",
                    c("SET", "k", "v4", "px", "1500", "xx"), "+OK\r\n",
                    c("PTTL", "k"), ":1500\r\n",
                    c("SET", "n", "v", "NX", "EX", "10"), "+OK\r\n",
                    c("SET", "n", "v", "EX", "10", "EX", "20"), "+OK\r\n",
                    c("TTL", "n"), ":20\r\n",
                    c("SET", "n", "v", "NX", "NX"), "$-1\r\n",
                    c("GET", "k"), "$2\r\nv4\r\n");
        }
    }

    @Test
    void setOptionErrorsInRedisOrder() throws Exception {
        try (TestServer t = new TestServer()) {
            check(t,
                    c("SET", "k", "v", "NX", "XX"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "EX", "10", "PX", "10"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "EX"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "FOO"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "EX", "abc", "NX", "XX"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "EX", "0", "FOO"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "KEEPTTL", "EX", "10"), "-ERR syntax error\r\n",
                    c("SET", "k", "v", "KEEPTTL"), "-ERR SET option KEEPTTL is not supported\r\n",
                    c("SET", "k", "v", "get"), "-ERR SET option get is not supported\r\n",
                    c("SET", "k", "v", "EXAT", "abc"), "-ERR SET option EXAT is not supported\r\n",
                    c("SET", "k", "v", "PXAT", "1"), "-ERR SET option PXAT is not supported\r\n",
                    c("SET", "k", "v", "EX", "abc"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "k", "v", "EX", "+10"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "k", "v", "PX", "010"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "k", "v", "EX", "1.5"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "k", "v", "EX", "-0"), "-ERR value is not an integer or out of range\r\n",
                    c("SET", "k", "v", "EX", "0"), "-ERR invalid expire time in 'set' command\r\n",
                    c("SET", "k", "v", "PX", "-5"), "-ERR invalid expire time in 'set' command\r\n",
                    c("SET", "k", "v", "EX", "9223372036854775"), "-ERR invalid expire time in 'set' command\r\n",
                    c("SET", "k", "v", "EX", "9223372036854775808"), "-ERR value is not an integer or out of range\r\n",
                    c("PING"), "+PONG\r\n");
            assertEquals(0L, (long) t.view(v -> v.lastAssigned()), "no error wrote anything");
        }
    }

    @Test
    void expirePexpireTtlPttlPersist() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("SET", "k", "v"), "+OK\r\n",
                    c("EXPIRE", "k", "100"), ":1\r\n",
                    c("TTL", "k"), ":100\r\n",
                    c("PEXPIRE", "k", "2500"), ":1\r\n",
                    c("PTTL", "k"), ":2500\r\n",
                    c("TTL", "k"), ":3\r\n",
                    c("PERSIST", "k"), ":1\r\n",
                    c("PERSIST", "k"), ":0\r\n",
                    c("TTL", "k"), ":-1\r\n",
                    c("EXPIRE", "nokey", "10"), ":0\r\n",
                    c("PERSIST", "nokey"), ":0\r\n",
                    c("TTL", "nokey"), ":-2\r\n",
                    c("PTTL", "nokey"), ":-2\r\n",
                    c("EXPIRE", "k", "0"), ":1\r\n",
                    c("GET", "k"), "$-1\r\n",
                    c("SET", "k", "v"), "+OK\r\n",
                    c("PEXPIRE", "k", "-1"), ":1\r\n",
                    c("EXISTS", "k"), ":0\r\n");
        }
    }

    @Test
    void expireErrors() throws Exception {
        try (TestServer t = new TestServer()) {
            check(t,
                    c("EXPIRE", "k"), "-ERR wrong number of arguments for 'expire' command\r\n",
                    c("PEXPIRE", "k"), "-ERR wrong number of arguments for 'pexpire' command\r\n",
                    c("TTL"), "-ERR wrong number of arguments for 'ttl' command\r\n",
                    c("PTTL", "a", "b"), "-ERR wrong number of arguments for 'pttl' command\r\n",
                    c("PERSIST"), "-ERR wrong number of arguments for 'persist' command\r\n",
                    c("EXPIRE", "nokey", "10", "FOO"), "-ERR Unsupported option FOO\r\n",
                    c("EXPIRE", "k", "1", "2", "3"), "-ERR Unsupported option 2\r\n",
                    c("EXPIRE", "k", "10", "NX"), "-ERR EXPIRE option NX is not supported\r\n",
                    c("PEXPIRE", "k", "10", "gt", "LT"), "-ERR PEXPIRE option gt is not supported\r\n",
                    c("EXPIRE", "k", "10", "NX", "FOO"), "-ERR Unsupported option FOO\r\n",
                    c("EXPIRE", "nokey", "abc"), "-ERR value is not an integer or out of range\r\n",
                    c("EXPIRE", "nokey", "007"), "-ERR value is not an integer or out of range\r\n",
                    c("EXPIRE", "k", "9223372036854775"), "-ERR invalid expire time in 'expire' command\r\n",
                    c("EXPIRE", "k", "-9223372036854776"), "-ERR invalid expire time in 'expire' command\r\n",
                    c("PEXPIRE", "k", "9223372036854775807"), "-ERR invalid expire time in 'pexpire' command\r\n",
                    c("PING"), "+PONG\r\n");
            assertEquals(0L, (long) t.view(v -> v.lastAssigned()), "no error wrote anything");
        }
    }

    /**
     * ADR-009, section 6: SET with a time, EXPIRE and PERSIST hold exactly their staged bytes while
     * pending (the surplus of the request came back at execution), and the rest comes back at commit;
     * a return above the take would stop the server. Here rather than in the layer-independent
     * CreditsTest, so that it runs on both connection layers.
     */
    @Test
    void aSetWithAnExpiryNeverReturnsMoreThanItTook() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            StringBuilder inline = new StringBuilder();
            for (int i = 0; i < 100; i++) {
                inline.append("SET k").append(i).append(" v PX 100000\n");
                inline.append("EXPIRE k").append(i).append(" 50\n");
                inline.append("PERSIST k").append(i).append('\n');
            }
            c.sendRaw(inline.toString());
            TestServer.await("300 commands executed", () -> t.view(v -> v.lastAssigned()) == 300L);
            long staged = 0;
            for (int i = 0; i < 100; i++) {
                int key = ("k" + i).length();
                staged += 3 * (WRITE + KEY) + (key + 1 + 8) + (key + 8) + (key + 8); // Put with an expiry, Expire, Expire(none)
            }
            long expected = staged;
            TestServer.await("pending-write credit equals the staged bytes",
                    () -> t.server.creditSnapshot().pendingWriteInUse() == expected);
            t.stage.releaseAll();
            assertEquals(300, c.readTexts(300).size());
            // The client is still connected, so the server is not idle: only these two must be back to 0.
            TestServer.await("every inbox slot and pending-write byte came back", () -> {
                Credits.Snapshot s = t.server.creditSnapshot();
                return s.inboxInUse() == 0 && s.pendingWriteInUse() == 0;
            });
            assertEquals(java.util.List.of(), t.fatals, "a return above the take stops the server");
        }
    }
}
