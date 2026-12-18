package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The plan's Day 2 checks, over real sockets with the controllable commit stage: a pipelined SET
 * then GET gets the new value once the SET commits; another client's GET waits for that commit and
 * never sees an uncommitted value.
 */
class Day2ChecksTest {

    private static void commitOld(TestServer t) throws Exception {
        RespClient setup = t.client();
        setup.send("SET", "k", "old");
        assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
        t.stage.releaseAll();
        assertEquals("+OK\r\n", setup.readText());
    }

    private static int held(TestServer t, Connection c) {
        return t.view(v -> v.heldReplies(c.session));
    }

    @Test
    void pipelinedSetThenGetGetsTheNewValueAfterTheCommit() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            commitOld(t);
            RespClient a = t.client();
            a.send(new String[] {"SET", "k", "new"}, new String[] {"GET", "k"});
            TestServer.await("both executed", () -> t.executed() == 3);
            Connection conn = t.server.connections().stream().filter(c -> c.executed.get() == 2).findFirst().orElseThrow();
            assertEquals(List.of(2L), t.view(v -> v.pendingSeqs()), "the SET is pending");
            assertEquals(2, held(t, conn), "the GET already executed: it read the pending value and waits with the SET");
            assertEquals(0, a.available(), "nothing is sent before the commit");
            t.stage.releaseAll();
            assertEquals(List.of("+OK\r\n", "$3\r\nnew\r\n"), a.readTexts(2));
        }
    }

    /** B is the real redis-cli: its GET waits while A's SET is pending, then prints the committed value. */
    @Test
    void anotherClientsGetWaitsForTheCommit() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            commitOld(t);
            RespClient a = t.client();
            a.send("SET", "k", "new");
            TestServer.await("A's SET executed", () -> t.executed() == 2);
            Process b = RedisCli.start(t, new byte[0], "GET", "k");
            TestServer.await("B's GET executed", () -> t.executed() == 3);
            assertEquals(2L, t.server.connections().stream().filter(c -> held(t, c) == 1).count(),
                    "A's reply and B's reply are each held");
            assertTrue(b.isAlive(), "redis-cli is still waiting for its reply");
            assertEquals(0, b.getInputStream().available(), "and has printed nothing");
            t.stage.releaseAll();
            assertEquals("+OK\r\n", a.readText());
            RedisCli.Run run = RedisCli.finish(b);
            assertEquals("new\n", run.text(), run.err());
        }
    }

    /**
     * If A's SET fails, B never sees its value: B's GET, which read it while pending, gets an
     * error, and B's next GET sees the committed value. Repeated with fresh servers, B's GET racing
     * A's SET from separate threads.
     */
    @Test
    void anotherClientNeverSeesAValueWhoseWriteFails() throws Exception {
        for (int round = 0; round < 20; round++) {
            try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
                commitOld(t);
                RespClient a = t.client();
                RespClient b = t.client();
                Thread sender = Thread.ofVirtual().start(() -> {
                    try {
                        a.send("SET", "k", "new");
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                b.send("GET", "k");
                sender.join();
                TestServer.await("both executed", () -> t.executed() == 3);
                t.stage.failNow();
                String got = b.readText();
                assertTrue(got.equals("$3\r\nold\r\n") || got.startsWith("-UNCERTAIN persistence failed at seq 2"),
                        "round " + round + ": B saw " + got);
                b.send("GET", "k");
                assertEquals("$3\r\nold\r\n", b.readText(), "round " + round);
                assertTrue(a.readText().startsWith("-UNCERTAIN"), "round " + round);
            }
        }
    }
}
