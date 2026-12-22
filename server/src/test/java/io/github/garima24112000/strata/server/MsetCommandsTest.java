package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 7 over sockets, on both connection layers: {@code MSET}'s reply, a repeated key,
 * arity errors (each leaves the connection usable), TTLs cleared, {@code -READONLY} after a failure,
 * and its write credit.
 */
class MsetCommandsTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;


    private static String[] c(String... args) {
        return args;
    }

    private static void check(TestServer t, Object... commandsAndReplies) throws Exception {
        RespClient client = t.client();
        List<String[]> commands = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < commandsAndReplies.length; i += 2) {
            commands.add((String[]) commandsAndReplies[i]);
            expected.add((String) commandsAndReplies[i + 1]);
        }
        client.send(commands.toArray(String[][]::new));
        List<String> got = client.readTexts(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), got.get(i), "reply " + i + " to " + String.join(" ", commands.get(i)));
        }
    }

    @Test
    void msetSetsEveryKeyAndARepeatedKeyTakesItsLastValue() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            check(t,
                    c("MSET", "a", "1", "b", "2"), "+OK\r\n",
                    c("MGET", "a", "b"), "*2\r\n$1\r\n1\r\n$1\r\n2\r\n",
                    c("mset", "x", "1", "y", "2", "x", "3"), "+OK\r\n",
                    c("MGET", "x", "y", "x"), "*3\r\n$1\r\n3\r\n$1\r\n2\r\n$1\r\n3\r\n",
                    c("MSET", "e", ""), "+OK\r\n",
                    c("GET", "e"), "$0\r\n\r\n",
                    c("SET", "t", "v", "EX", "100"), "+OK\r\n",
                    c("TTL", "t"), ":100\r\n",
                    c("MSET", "t", "w", "u", "v"), "+OK\r\n",
                    c("TTL", "t"), ":-1\r\n",
                    c("GET", "t"), "$1\r\nw\r\n");
            assertEquals(5L, (long) t.<Long>view(v -> v.lastAssigned()), "one seq per MSET, one per SET");
        }
    }

    @Test
    void anOddOrMissingArgumentCountIsAnArityError() throws Exception {
        try (TestServer t = new TestServer()) {
            String arity = "-ERR wrong number of arguments for 'mset' command\r\n";
            check(t,
                    c("MSET"), arity,
                    c("MSET", "a"), arity,
                    c("MSET", "a", "1", "b"), arity,
                    c("EXISTS", "a", "b"), ":0\r\n",
                    c("PING"), "+PONG\r\n");
            assertEquals(0L, (long) t.<Long>view(v -> v.lastAssigned()), "an arity error is not a write");
        }
    }

    /** ADR-003, section 6: after a failure, MSET is refused and changes nothing. */
    @Test
    void afterAFailureMsetIsReadOnly() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.send(c("MSET", "a", "1", "b", "1"));
            TestServer.await("the first MSET executed", () -> t.view(v -> v.lastAssigned()) == 1L);
            t.stage.releaseAll();
            assertEquals("+OK\r\n", c.readText());
            c.send(c("MSET", "a", "2", "b", "2"));
            TestServer.await("the second MSET executed", () -> t.view(v -> v.lastAssigned()) == 2L);
            t.stage.failNow(); // fails from 2
            assertEquals("-UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown\r\n", c.readText());
            c.send(c("MSET", "a", "3", "c", "3"), c("MGET", "a", "b", "c"));
            assertEquals(List.of("-READONLY persistence failed at seq 2; no writes are accepted until restart\r\n",
                    "*3\r\n$1\r\n1\r\n$1\r\n1\r\n$-1\r\n"), c.readTexts(2));
            assertEquals(List.of(1L, 2L), t.stage.submittedSeqs());
        }
    }

    /**
     * ADR-002, section 4 with ADR-009, section 6: an MSET's staged bytes (every key and value, a
     * repeated key once) never exceed the credit it took, so the pending-write credit in use is exactly
     * what it staged, and all of it comes back.
     */
    @Test
    void anMsetHoldsTheCreditOfWhatItStaged() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.send(c("MSET", "k1", "value-1", "k2", "value-22", "k1", "v"), c("MSET", "abc", "x"));
            TestServer.await("both executed", () -> t.view(v -> v.lastAssigned()) == 2L);
            long staged = (WRITE + 2 * KEY + (2 + 8) + (2 + 1)) + (WRITE + KEY + 3 + 1);
            TestServer.await("pending-write credit equals the staged bytes",
                    () -> t.server.creditSnapshot().pendingWriteInUse() == staged);
            t.stage.releaseAll();
            assertEquals(List.of("+OK\r\n", "+OK\r\n"), c.readTexts(2));
            TestServer.await("every inbox slot and pending-write byte came back", () -> {
                Credits.Snapshot s = t.server.creditSnapshot();
                return s.inboxInUse() == 0 && s.pendingWriteInUse() == 0;
            });
            assertEquals(List.of(), t.fatals);
        }
    }
}
