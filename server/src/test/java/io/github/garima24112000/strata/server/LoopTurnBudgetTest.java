package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The event loop's per-turn budgets (ADR-001, section 2): one connection gets at most
 * {@code loopCommandsPerTurn} commands admitted in one turn, however many fit in the bytes it read,
 * and a command resumed from parked counts; and at most {@code loopRepliesPerTurn} replies written,
 * however many fit in 64 KiB. No assertion is about time: the tests count commands and replies.
 *
 * <p>To make the count independent of timing, the loop thread is held (a task that waits) while the
 * client writes, and the client's send buffer is small: a blocking write returns only once all but
 * a send buffer's worth of bytes are acknowledged, that is, in the server's receive buffer. So when
 * the loop is let go, its first read finds a full 16 KiB.
 */
@Tag("layer-independent") // the event loop only (the budget is the loop's): runs once, in :server:test
class LoopTurnBudgetTest {
    private static final int BUDGET = 64;
    private static final int REPLY_BUDGET = 100;
    private static final byte[] PING = "PING\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int CLIENT_SEND_BUFFER = 8 * 1024;

    private static TestServer server(ServerConfig config, ControllableCommitStage stage) throws IOException {
        return new TestServer(config.withLoopCommandsPerTurn(BUDGET).withLoopRepliesPerTurn(REPLY_BUDGET), stage,
                ReplyObserver.NONE,
                ServerConfig.Layer.EVENT_LOOP);
    }

    /** Holds the loop thread until the returned latch is counted down. */
    private static CountDownLatch holdTheLoop(TestServer t) throws InterruptedException {
        EventLoop loop = (EventLoop) t.server.layer();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        loop.wakeups.post(() -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        held.await();
        return release;
    }

    /** Writes {@code bytes} and checks that at least one full read of the loop has arrived at the server. */
    private static void sendWhileHeld(RespClient c, byte[] bytes) throws IOException {
        int sendBuffer = c.socket.getSendBufferSize();
        assertTrue(bytes.length - sendBuffer >= EventLoop.READ_BUDGET, "precondition: at least " + EventLoop.READ_BUDGET
                + " bytes are in the server's receive buffer when the write returns (wrote " + bytes.length
                + ", the client's send buffer is " + sendBuffer + ")");
        c.sendRaw(bytes);
    }

    private static byte[] repeat(byte[] one, int times) {
        byte[] all = new byte[one.length * times];
        for (int i = 0; i < times; i++) {
            System.arraycopy(one, 0, all, i * one.length, one.length);
        }
        return all;
    }

    private static void readPongs(RespClient c, int n) throws IOException {
        for (int i = 0; i < n; i++) {
            assertEquals("+PONG\r\n", c.readText(), "reply " + i);
        }
    }

    /**
     * 16 KiB holds about 2,700 inline PINGs. Without a command budget all of them are admitted in
     * the turn that reads them.
     */
    @Test
    void oneTurnAdmitsAtMostTheBudgetHoweverManyCommandsWereRead() throws Exception {
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(1 << 20);
        try (TestServer t = server(config, ControllableCommitStage.running())) {
            RespClient c = t.client(0, CLIENT_SEND_BUFFER);
            LoopConnection conn = (LoopConnection) t.onlyConnection();
            int pings = (EventLoop.READ_BUDGET + c.socket.getSendBufferSize()) / PING.length + 1;
            CountDownLatch release = holdTheLoop(t);
            sendWhileHeld(c, repeat(PING, pings));
            release.countDown();
            readPongs(c, pings);
            assertEquals(BUDGET, conn.mostAdmittedInOneTurn,
                    "commands admitted in one turn: the budget, though one read holds about " + EventLoop.READ_BUDGET / PING.length);
            // Each read's leftover is copied once and then consumed in place over the next turns.
            assertTrue(conn.keptBytesCopied <= (long) pings * PING.length,
                    "bytes copied into kept input: " + conn.keptBytesCopied + ", of " + pings * PING.length + " sent");
        }
    }

    /**
     * A command parked for the connection's credit and resumed counts against the turn in which it is
     * admitted. 2 x BUDGET SETs are held by a paused commit stage, which uses the whole limit of
     * unanswered commands, so the first PING parks with the rest of the input kept. Once every SET
     * is released (with the loop held, so it sees all the credit at once), the turn that resumes
     * the PING has credit for 2 x BUDGET commands: it must stop at BUDGET, the PING included.
     */
    @Test
    void aResumedParkedCommandCountsAgainstItsTurn() throws Exception {
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(2 * BUDGET);
        try (TestServer t = server(config, ControllableCommitStage.paused())) {
            RespClient c = t.client(0, CLIENT_SEND_BUFFER);
            LoopConnection conn = (LoopConnection) t.onlyConnection();
            byte[] sets = repeat("SET k v\r\n".getBytes(StandardCharsets.US_ASCII), 2 * BUDGET);
            int pings = (EventLoop.READ_BUDGET + c.socket.getSendBufferSize()) / PING.length + 1 - sets.length / PING.length;
            byte[] all = new byte[sets.length + pings * PING.length];
            System.arraycopy(sets, 0, all, 0, sets.length);
            System.arraycopy(repeat(PING, pings), 0, all, sets.length, pings * PING.length);

            CountDownLatch release = holdTheLoop(t);
            sendWhileHeld(c, all);
            release.countDown();
            TestServer.await("the first PING parked for the connection's credit", conn::waitsForConnectionCredit);
            assertTrue(conn.mostAdmittedInOneTurn <= BUDGET, "before the resume: " + conn.mostAdmittedInOneTurn);

            release = holdTheLoop(t);
            t.stage.resume();
            TestServer.await("every SET released", () -> conn.credits.snapshot().commands() == 0);
            release.countDown();

            for (int i = 0; i < 2 * BUDGET; i++) {
                assertEquals("+OK\r\n", c.readText(), "SET reply " + i);
            }
            readPongs(c, pings);
            assertEquals(BUDGET, conn.mostAdmittedInOneTurn, "commands admitted in one turn, the resumed PING included");
        }
    }

    /**
     * 64 KiB holds about 9,000 "+PONG" replies. A SET held by the paused commit stage holds the
     * replies of the PINGs behind it in the gate; with the loop held, the stage commits, so every
     * reply is in the outbound queue at once when the loop goes on. One turn must take at most the
     * reply budget of them.
     */
    @Test
    void oneTurnWritesAtMostTheReplyBudgetHoweverManyFitIn64KiB() throws Exception {
        int pings = 2_000;
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(1 << 20);
        try (TestServer t = server(config, ControllableCommitStage.paused())) {
            RespClient c = t.client();
            LoopConnection conn = (LoopConnection) t.onlyConnection();
            byte[] all = new byte[9 + pings * PING.length];
            System.arraycopy("SET k v\r\n".getBytes(StandardCharsets.US_ASCII), 0, all, 0, 9);
            System.arraycopy(repeat(PING, pings), 0, all, 9, pings * PING.length);
            c.sendRaw(all);
            TestServer.await("every command admitted", () -> conn.credits.snapshot().commands() == pings + 1);
            assertEquals(0, conn.mostRepliesInOneTurn, "no reply is released before the commit");

            CountDownLatch release = holdTheLoop(t);
            t.stage.resume();
            TestServer.await("every reply released", () -> conn.credits.snapshot().commands() == 0);
            release.countDown();

            assertEquals("+OK\r\n", c.readText());
            readPongs(c, pings);
            assertEquals(REPLY_BUDGET, conn.mostRepliesInOneTurn, "replies taken in one turn, though "
                    + EventLoop.WRITE_BUDGET / "+PONG\r\n".length() + " fit in the staging buffer");
        }
    }

    /**
     * The byte budget: one turn reads at most 16 KiB, even when one large request has much more
     * waiting (the command budget does not bound a single command). About three reads' worth of one
     * SET's bytes are in the server's receive buffer when the loop is let go.
     */
    @Test
    void oneTurnReadsAtMostTheByteBudgetOfALargeRequest() throws Exception {
        try (TestServer t = server(ServerConfig.defaults(), ControllableCommitStage.running())) {
            RespClient c = t.client(0, CLIENT_SEND_BUFFER);
            LoopConnection conn = (LoopConnection) t.onlyConnection();
            int value = 3 * EventLoop.READ_BUDGET + c.socket.getSendBufferSize();
            byte[] set = RespClient.command("SET".getBytes(StandardCharsets.US_ASCII), "big".getBytes(StandardCharsets.US_ASCII),
                    new byte[value]);
            CountDownLatch release = holdTheLoop(t);
            sendWhileHeld(c, set);
            release.countDown();
            assertEquals("+OK\r\n", c.readText());
            assertTrue(set.length - c.socket.getSendBufferSize() > 2 * EventLoop.READ_BUDGET, "precondition");
            assertEquals(EventLoop.READ_BUDGET, conn.mostReadInOneTurn, "bytes read in one turn");
        }
    }
}
