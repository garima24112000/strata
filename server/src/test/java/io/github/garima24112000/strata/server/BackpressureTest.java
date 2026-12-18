package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A client that sends 1,000,000 commands before reading any reply (ADR-002, section 4): it either
 * receives every reply or is closed by the stall rule, with the reason logged. It never hangs.
 */
class BackpressureTest {
    private static final int COMMANDS = 1_000_000;
    /** Kernel buffers large enough for 1,000,000 small replies beyond the 16 MiB counted output. */
    private static final int SOCKET_BUFFER = 4 << 20;

    private static void sendMany(RespClient c, byte[] command, int count) throws IOException {
        OutputStream out = c.socket.getOutputStream();
        int perChunk = Math.max(1, (256 << 10) / command.length);
        byte[] chunk = new byte[perChunk * command.length];
        for (int i = 0; i < perChunk; i++) {
            System.arraycopy(command, 0, chunk, i * command.length, command.length);
        }
        int sent = 0;
        while (sent < count) {
            int n = Math.min(perChunk, count - sent);
            out.write(chunk, 0, n * command.length);
            sent += n;
        }
        out.flush();
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void millionSmallRepliesAllArrive() throws Exception {
        ServerConfig config = ServerConfig.defaults().withSocketSendBuffer(SOCKET_BUFFER).withStallTime(Duration.ofSeconds(10));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            RespClient c = t.client(SOCKET_BUFFER);
            sendMany(c, RespClient.command("PING"), COMMANDS);
            byte[] expected = "+PONG\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            java.io.InputStream in = c.socket.getInputStream();
            long total = (long) COMMANDS * expected.length;
            byte[] buf = new byte[1 << 16];
            long got = 0;
            while (got < total) {
                int n = in.read(buf);
                assertTrue(n > 0, "connection ended after " + got + " of " + total + " reply bytes");
                for (int i = 0; i < n; i++) {
                    assertEquals(expected[(int) ((got + i) % expected.length)], buf[i], "byte " + (got + i));
                }
                got += n;
            }
            assertTrue(!t.log.contains("stall rule"), "not closed by the stall rule");
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void millionLargeRepliesAreClosedByTheStallRuleWhileOthersAreServed() throws Exception {
        ServerConfig config = ServerConfig.defaults().withStallTime(Duration.ofSeconds(2));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            RespClient setup = t.client();
            setup.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[1 << 20]));
            assertEquals("+OK\r\n", setup.readText());

            RespClient greedy = t.client();
            IOException ended = assertThrows(IOException.class,
                    () -> sendMany(greedy, RespClient.command("GET", "big"), COMMANDS),
                    "the server closes the connection; the client's sending fails instead of hanging");

            assertTrue(t.log.contains("stall rule: reading stopped by the output limit and no reply bytes accepted for 2000 ms"),
                    "the reason is logged; " + ended);
            setup.send("PING");
            assertEquals("+PONG\r\n", setup.readText(), "other clients are answered");
        }
    }

    /**
     * Replies held by the gate because the commit stage is slow are not the client's fault: with
     * the counted output over the soft limit and the client reading, the stall rule must not close
     * the connection (ADR-002, section 4).
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void repliesHeldByASlowCommitDoNotTriggerTheStallRule() throws Exception {
        ServerConfig config = ServerConfig.defaults().withOutputSoftLimit(1_000).withStallTime(Duration.ofSeconds(1));
        try (TestServer t = new TestServer(config, ControllableCommitStage.paused())) {
            RespClient c = t.client();
            String[] get = {"GET", "k"};
            String[][] first = new String[21][];
            first[0] = new String[] {"SET", "k", "v"};
            for (int i = 1; i <= 20; i++) {
                first[i] = get;
            }
            c.send(first);
            TestServer.await("all executed; their replies are held behind the SET", () -> t.executed() == 21);
            c.send(get); // counted output is now over the limit: the reader stops before this one
            Connection conn = t.server.connections().get(0);
            TestServer.await("the reader is stopped by the output limit", conn.credits::hasWaiter);
            // The scenario needs wall time: longer than the stall time while the commit is held.
            Thread.sleep(1_500);
            String[][] more = new String[19][];
            java.util.Arrays.fill(more, get);
            c.send(more);
            t.stage.releaseAll();
            List<String> replies = c.readTexts(41);
            assertEquals("+OK\r\n", replies.get(0));
            for (int i = 1; i < 41; i++) {
                assertEquals("$1\r\nv\r\n", replies.get(i), "reply " + i);
            }
            assertTrue(!t.log.contains("stall rule"), "not closed by the stall rule: " + t.log);
        }
    }

    /**
     * A client that sends many GETs of a 64 KiB value and never reads stops only itself: once its
     * socket is full and its reader is stopped by the output limit, another client's PING and GET
     * are still answered at once. The executor never waits for a connection (ADR-002, section 4).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void clientThatNeverReadsDoesNotStopOthers() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient other = t.client();
            other.sendRaw(RespClient.command("SET".getBytes(), "v".getBytes(), new byte[64 << 10]));
            assertEquals("+OK\r\n", other.readText());

            RespClient greedy = t.client();
            byte[] get = RespClient.command("GET", "v");
            Thread sender = Thread.ofVirtual().start(() -> {
                try {
                    sendMany(greedy, get, 5_000); // blocks once the server stops reading it
                } catch (IOException e) {
                    // closed at the end of the test
                }
            });
            TestServer.await("both connections registered", () -> t.server.connections().size() == 2);
            Connection conn = t.server.connections().stream().max(java.util.Comparator.comparingLong(c -> c.id)).orElseThrow();
            TestServer.await("the greedy client's reader is stopped", conn.credits::hasWaiter);

            for (int i = 0; i < 100; i++) {
                other.send("PING");
                assertEquals("+PONG\r\n", other.readText());
                other.send("GET", "v");
                assertEquals(64 << 10, ((io.github.garima24112000.strata.protocol.BulkString) other.read()).length());
            }
            assertTrue(conn.credits.snapshot().output() >= (16L << 20), "the greedy client was stopped by the output limit: "
                    + conn.credits.snapshot());
            greedy.close();
            sender.join();
        }
    }

    /**
     * The per-connection limit on unanswered commands: with the commit stage paused, the reader
     * admits exactly the limit and waits; when the replies are released it carries on.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void readerStopsAtUnansweredLimit() throws Exception {
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(10);
        try (TestServer t = new TestServer(config, ControllableCommitStage.paused())) {
            RespClient c = t.client();
            String[][] sets = new String[25][];
            for (int i = 0; i < sets.length; i++) {
                sets[i] = new String[] {"SET", "k" + i, "v"};
            }
            c.send(sets);
            Connection conn = t.server.connections().get(0);
            TestServer.await("the reader waits at the limit", conn.credits::hasWaiter);
            assertEquals(10, conn.credits.snapshot().commands());
            assertEquals(10L, (long) t.view(v -> v.lastAssigned()), "exactly the limit was admitted");
            t.stage.resume();
            List<String> replies = c.readTexts(25);
            assertEquals(25, replies.stream().filter("+OK\r\n"::equals).count());
            assertEquals(25L, (long) t.view(v -> v.lastAssigned()));
        }
    }
}
