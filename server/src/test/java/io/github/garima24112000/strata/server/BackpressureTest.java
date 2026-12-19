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

    /** How the greedy client's sending ended in {@link #greedyClientIsClosedByTheStallRule}. */
    enum Sending { COMPLETED, FAILED }

    /**
     * A client sends {@code commands} GETs of a 1 MiB value and reads nothing. It must be closed by
     * the stall rule, with the reason logged, while another client is still answered; then it reads
     * to the end, which comes with fewer replies than it sent commands.
     *
     * <p>The client reads nothing until the stall is logged: reading is progress and would reset
     * the stall timer. Its sending may block (the server stops reading it) and then fail when the
     * connection is closed, or may complete first if the kernel buffers hold every request; both
     * are accepted (journal, step 2.4: the test used to assume that sending must block).
     *
     * @param sendBuffer the client's SO_SNDBUF, or 0 for the system's (autotuned) size
     */
    private static Sending greedyClientIsClosedByTheStallRule(int commands, int sendBuffer) throws Exception {
        ServerConfig config = ServerConfig.defaults().withStallTime(Duration.ofSeconds(2));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            RespClient other = t.client();
            other.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[1 << 20]));
            assertEquals("+OK\r\n", other.readText());

            RespClient greedy = t.client(0, sendBuffer);
            TestServer.await("both connections registered", () -> t.server.connections().size() == 2);
            long id = t.server.connections().stream().mapToLong(c -> c.id).max().orElseThrow();
            java.util.concurrent.CompletableFuture<Sending> sent = new java.util.concurrent.CompletableFuture<>();
            Thread sender = Thread.ofVirtual().start(() -> {
                try {
                    sendMany(greedy, RespClient.command("GET", "big"), commands);
                    sent.complete(Sending.COMPLETED);
                } catch (IOException e) {
                    sent.complete(Sending.FAILED);
                }
            });

            String stalled = "connection " + id + ": stall rule:";
            long end = System.nanoTime() + config.stallTime().plus(TestServer.LIMIT).toNanos();
            while (!t.log.contains(stalled)) { // no sleep: other clients are served meanwhile
                assertTrue(System.nanoTime() < end, "the stall rule did not close the greedy client within the stall time "
                        + "plus " + TestServer.LIMIT + "; log " + t.log.lines());
                other.send("PING");
                assertEquals("+PONG\r\n", other.readText(), "other clients are answered");
            }

            long expected = (long) commands * (("$" + (1 << 20) + "\r\n").length() + (1 << 20) + 2);
            long got = 0;
            java.io.InputStream in = greedy.socket.getInputStream();
            byte[] buf = new byte[1 << 20];
            try {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    got += n;
                }
            } catch (IOException reset) {
                // a reset ends the connection too
            }
            assertTrue(got < expected, "the connection ended before every reply: " + got + " of " + expected + " bytes");
            Sending how = sent.get(TestServer.LIMIT.toSeconds(), TimeUnit.SECONDS);
            sender.join();
            System.out.println("greedy client's sending " + how + " (" + commands + " commands, send buffer " + sendBuffer + ")");
            other.send("PING");
            assertEquals("+PONG\r\n", other.readText(), "other clients are still answered");
            return how;
        }
    }

    /** The natural case: 1,000,000 commands with the system's buffers; either sending outcome. */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void millionLargeRepliesAreClosedByTheStallRuleWhileOthersAreServed() throws Exception {
        greedyClientIsClosedByTheStallRule(COMMANDS, 0);
    }

    /** Sending forced to block: a 16 KiB send buffer cannot hold 22 MB of requests. */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void stallRuleClosesAClientWhoseSendingBlocks() throws Exception {
        assertEquals(Sending.FAILED, greedyClientIsClosedByTheStallRule(COMMANDS, 16 << 10));
    }

    /** Sending forced to complete: 1,000 requests (22 KB) fit in the buffers at once. */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void stallRuleClosesAClientThatSentEverythingAndReadsNothing() throws Exception {
        assertEquals(Sending.COMPLETED, greedyClientIsClosedByTheStallRule(1_000, 0));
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
            TestServer.await("the reader is stopped by the output limit", conn::waitsForConnectionCredit);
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
            TestServer.await("the greedy client's reader is stopped", conn::waitsForConnectionCredit);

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
            Connection conn = t.onlyConnection();
            TestServer.await("the reader waits at the limit", conn::waitsForConnectionCredit);
            assertEquals(10, conn.credits.snapshot().commands());
            assertEquals(10L, (long) t.view(v -> v.lastAssigned()), "exactly the limit was admitted");
            t.stage.resume();
            List<String> replies = c.readTexts(25);
            assertEquals(25, replies.stream().filter("+OK\r\n"::equals).count());
            assertEquals(25L, (long) t.view(v -> v.lastAssigned()));
        }
    }

    /**
     * Writes held for their commit stop the reader only until they are released: with the stage
     * paused, the reader stops at the unanswered-command limit; when the stage resumes, reading
     * resumes and every command is admitted before the client reads any reply.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void heldWritesDoNotStopTheReaderForever() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            String[][] sets = new String[5_000][];
            for (int i = 0; i < sets.length; i++) {
                sets[i] = new String[] {"SET", "k" + i, "v"};
            }
            c.send(sets);
            Connection conn = t.onlyConnection();
            TestServer.await("the reader stops at the unanswered-command limit", conn::waitsForConnectionCredit);
            assertEquals(1_024L, (long) t.view(v -> v.lastAssigned()));
            t.stage.resume();
            TestServer.await("every SET admitted and executed without the client reading", () -> conn.executed.get() == 5_000);
            List<String> replies = c.readTexts(5_000);
            assertEquals(5_000, replies.stream().filter("+OK\r\n"::equals).count());
        }
    }

    /**
     * The pending-write credit stops write commands while the commit stage is stalled, but reads of
     * committed keys and PING from another client are still answered; when the stage resumes,
     * the waiting writes are admitted (ADR-002, section 4). The limit is lowered to 64 KiB here.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aStalledCommitStageStopsWritesButNotReadsOfCommittedKeys() throws Exception {
        ServerConfig config = ServerConfig.defaults().withPendingWriteBytes(64 << 10);
        try (TestServer t = new TestServer(config, ControllableCommitStage.paused())) {
            RespClient reader = t.client();
            reader.send("SET", "committed", "yes");
            assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
            t.stage.releaseAll();
            assertEquals("+OK\r\n", reader.readText());

            RespClient writer = t.client();
            byte[] value = new byte[1 << 10];
            java.io.ByteArrayOutputStream sets = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 200; i++) { // about 200 KiB of writes: more than the 64 KiB limit
                sets.writeBytes(RespClient.command("SET".getBytes(), ("w" + i).getBytes(), value));
            }
            writer.sendRaw(sets.toByteArray());
            TestServer.await("both connections registered", () -> t.server.connections().size() == 2);
            Connection conn = t.server.connections().stream().max(java.util.Comparator.comparingLong(c -> c.id)).orElseThrow();
            // Stable once every admitted write has executed: each returns the credit it took beyond
            // its staged bytes at execution, which can admit one more (ADR-002, section 4).
            TestServer.await("a write waits for credit and every admitted write has executed",
                    () -> t.server.creditSnapshot().pendingWriteWaiters() == 1
                            && conn.executed.get() == t.view(v -> v.lastAssigned()) - 1);
            long admitted = t.view(v -> v.lastAssigned());
            assertTrue(admitted > 1 && admitted < 201, "some writes admitted, not all: " + admitted);

            for (int i = 0; i < 20; i++) {
                reader.send(new String[] {"GET", "committed"}, new String[] {"PING"});
                assertEquals(List.of("$3\r\nyes\r\n", "+PONG\r\n"), reader.readTexts(2));
            }
            assertEquals(admitted, (long) t.view(v -> v.lastAssigned()), "no further write was admitted meanwhile");

            t.stage.resume();
            List<String> replies = writer.readTexts(200);
            assertEquals(200, replies.stream().filter("+OK\r\n"::equals).count());
        }
    }

    /**
     * The stall timer restarts whenever the socket accepts a piece of reply bytes (up to 64 KiB,
     * ADR-002, section 4): a client that reads 64 KiB at a time with pauses shorter than the stall
     * time is never closed, though its writer is blocked in between (small socket buffers).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void stallTimerResetsOnProgress() throws Exception {
        ServerConfig config = ServerConfig.defaults().withOutputSoftLimit(16 << 10).withStallTime(Duration.ofMillis(800))
                .withSocketSendBuffer(4 << 10);
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            RespClient setup = t.client();
            setup.sendRaw(RespClient.command("SET".getBytes(), "v".getBytes(), new byte[1 << 10]));
            assertEquals("+OK\r\n", setup.readText());

            RespClient slow = t.client(4 << 10);
            int count = 2_000; // about 2 MiB of replies
            long replyBytes = (long) count * ("$1024\r\n".length() + 1024 + 2);
            // The writer must be blocked between reads, so the replies must be far more than the
            // kernel buffers hold. The system may give more than was asked: macOS reported a
            // 326,640-byte receive buffer for a request of 4 KiB (journal, step 2.4).
            int sendBuffer;
            try (java.net.Socket probe = new java.net.Socket()) {
                probe.setSendBufferSize(4 << 10);
                sendBuffer = probe.getSendBufferSize();
            }
            long buffers = slow.socket.getReceiveBufferSize() + (long) sendBuffer;
            assertTrue(replyBytes >= 3 * buffers, "replies " + replyBytes + " bytes, buffers " + buffers + " bytes");
            byte[] get = RespClient.command("GET", "v");
            Thread sender = Thread.ofVirtual().start(() -> {
                try {
                    sendMany(slow, get, count);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            java.io.InputStream in = slow.socket.getInputStream();
            long expected = replyBytes;
            long got = 0;
            byte[] buf = new byte[16 << 10];
            long start = System.nanoTime();
            long sincePause = 0;
            while (got < expected) {
                int n = in.read(buf);
                assertTrue(n > 0, "connection ended after " + got + " of " + expected + " bytes");
                got += n;
                sincePause += n;
                if (sincePause >= ThreadConnection.WRITE_PIECE) {
                    Thread.sleep(200); // slower than the socket, each pause shorter than the stall time
                    sincePause = 0;
                }
            }
            sender.join();
            assertTrue(System.nanoTime() - start > Duration.ofMillis(2_000).toNanos(), "the client was slow for longer than the stall time");
            assertTrue(!t.log.contains("stall rule"), "never closed by the stall rule");
        }
    }

    /** Large values read normally are not cut off: four GETs of a 64 MiB value, pipelined. */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void largeValuesReadNormallyAreNotCutOff() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            int size = 64 << 20;
            c.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[size]));
            assertEquals("+OK\r\n", c.readText());
            // Direct memory while the replies are written: a heap buffer passed whole to
            // SocketChannel.write would be copied into a temporary direct buffer as large as the
            // value, on every call (ADR-001, section 2). Sampled, because such a buffer can be freed
            // again before the end.
            java.lang.management.BufferPoolMXBean direct = java.lang.management.ManagementFactory
                    .getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class).stream()
                    .filter(b -> b.getName().equals("direct")).findFirst().orElseThrow();
            long before = direct.getMemoryUsed();
            java.util.concurrent.atomic.AtomicLong peak = new java.util.concurrent.atomic.AtomicLong(before);
            java.util.concurrent.atomic.AtomicBoolean sampling = new java.util.concurrent.atomic.AtomicBoolean(true);
            Thread sampler = Thread.ofPlatform().daemon().start(() -> {
                while (sampling.get()) {
                    peak.accumulateAndGet(direct.getMemoryUsed(), Math::max);
                    Thread.onSpinWait();
                }
            });
            c.send(new String[] {"GET", "big"}, new String[] {"GET", "big"}, new String[] {"GET", "big"}, new String[] {"GET", "big"});
            byte[] header = ("$" + size + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            long expected = 4L * (header.length + size + 2);
            java.io.InputStream in = c.socket.getInputStream();
            byte[] buf = new byte[1 << 20];
            long got = 0;
            while (got < expected) {
                int n = in.read(buf);
                assertTrue(n > 0, "connection ended after " + got + " of " + expected + " bytes");
                got += n;
            }
            sampling.set(false);
            sampler.join();
            long grew = Math.max(peak.get(), direct.getMemoryUsed()) - before;
            assertTrue(grew < 16L << 20, "direct memory grew by " + grew + " bytes while 64 MiB replies were written");
            c.send("PING");
            assertEquals("+PONG\r\n", c.readText());
            assertTrue(!t.log.contains("stall rule"));
        }
    }
}
