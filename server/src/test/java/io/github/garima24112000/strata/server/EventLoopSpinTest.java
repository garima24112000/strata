package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The event loop does not spin (ADR-001, section 2: interest sets): with nothing to do, its select
 * count stays flat while connections are idle, parked with more input waiting in the socket,
 * half-closed with a reply waiting for a commit, writing to a socket that does not accept, and after
 * such a write has finished.
 *
 * <p>A spin can only be seen over some time, so each state is watched for {@link #WATCH_MS}; the
 * assertion is on the number of selects in that window, not on time. A loop that spins makes
 * thousands of selects in it; one that sleeps makes none (at most {@link #ALLOWED} are allowed, for
 * a turn still finishing as the window starts). No stall deadline is set in any state (the stall
 * time is the default 60 s), so no select timeout falls in a window.
 */
@Tag("layer-independent") // the event loop only (it counts the loop's selects): runs once, in :server:test
class EventLoopSpinTest {
    private static final long WATCH_MS = 300;
    private static final long ALLOWED = 2;

    private static TestServer server(ServerConfig config, ControllableCommitStage stage) throws IOException {
        return new TestServer(config, stage, ReplyObserver.NONE, ServerConfig.Layer.EVENT_LOOP);
    }

    private static void assertFlat(TestServer t, String state) throws InterruptedException {
        EventLoop loop = (EventLoop) t.server.layer();
        long before = loop.selects;
        Thread.sleep(WATCH_MS);
        long selects = loop.selects - before;
        assertTrue(selects <= ALLOWED, state + ": the loop made " + selects + " selects in " + WATCH_MS
                + " ms with nothing to do (it spins)");
    }

    /**
     * Waits until the loop made no select for 50 ms: after a GET, the loop writes until the kernel's
     * buffers on both sides are full, which takes a few turns (9 to 11 selects in the first 25 ms,
     * measured), then the socket stops accepting. A loop that spins never settles: the wait fails.
     */
    private static void settle(TestServer t, String state) throws InterruptedException {
        EventLoop loop = (EventLoop) t.server.layer();
        long end = System.nanoTime() + TestServer.LIMIT.toNanos();
        long last = loop.selects;
        while (true) {
            Thread.sleep(50);
            long now = loop.selects;
            if (now == last) {
                return;
            }
            assertTrue(System.nanoTime() < end, state + ": the loop never stopped selecting (it spins)");
            last = now;
        }
    }

    @Test
    void idleConnections() throws Exception {
        try (TestServer t = server(ServerConfig.defaults(), ControllableCommitStage.running())) {
            for (int i = 0; i < 3; i++) {
                RespClient c = t.client();
                c.send("PING");
                assertEquals("+PONG\r\n", c.readText());
            }
            assertFlat(t, "three idle connections");
        }
    }

    /** OP_READ must be off while a command is parked, even with more input in the socket. */
    @Test
    void parkedWithMoreInputWaiting() throws Exception {
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(1);
        try (TestServer t = server(config, ControllableCommitStage.paused())) {
            RespClient c = t.client();
            Connection conn = t.onlyConnection();
            c.send("SET", "a", "1"); // admitted; its reply waits for the commit, so it holds the one credit
            TestServer.await("the SET admitted", () -> conn.credits.snapshot().commands() == 1);
            c.send("SET", "b", "2");
            TestServer.await("the second SET parked for the connection's credit", conn::waitsForConnectionCredit);
            c.send("PING"); // stays in the server's socket: it is readable from now on
            assertFlat(t, "a command parked, more input in the socket");
            t.stage.resume();
            assertEquals(java.util.List.of("+OK\r\n", "+OK\r\n", "+PONG\r\n"), c.readTexts(3));
        }
    }

    /** OP_READ must be off after end of input, which a socket reports as readable for ever. */
    @Test
    void halfClosedWaitingForACommit() throws Exception {
        try (TestServer t = server(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            Connection conn = t.onlyConnection();
            c.send("SET", "a", "1");
            c.socket.shutdownOutput();
            TestServer.await("the server read the end of input", () -> conn.inputEnded);
            assertFlat(t, "half-closed, the reply waiting for a commit");
            t.stage.resume();
            assertEquals("+OK\r\n", c.readText());
            assertTrue(c.atEnd(), "closed once the reply was written");
        }
    }

    /** OP_WRITE is on only while there is something to write, and the socket's acceptance wakes the loop. */
    @Test
    void writeBlockedAndAfterItFinished() throws Exception {
        int size = 4 << 20;
        try (TestServer t = server(ServerConfig.defaults(), ControllableCommitStage.running())) {
            RespClient c = t.client(64 * 1024);
            c.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[size]));
            assertEquals("+OK\r\n", c.readText());
            c.send("GET", "big");
            settle(t, "a write the socket does not accept (the client reads nothing)");
            assertFlat(t, "a write the socket does not accept (the client reads nothing)");
            long expected = ("$" + size + "\r\n").length() + size + 2;
            InputStream in = c.socket.getInputStream();
            byte[] buf = new byte[1 << 16];
            long got = 0;
            while (got < expected) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, expected - got));
                assertTrue(n > 0, "the reply ended after " + got + " of " + expected + " bytes");
                got += n;
            }
            assertFlat(t, "after the blocked write finished");
            c.send("PING");
            assertEquals("+PONG\r\n", c.readText());
        }
    }
}
