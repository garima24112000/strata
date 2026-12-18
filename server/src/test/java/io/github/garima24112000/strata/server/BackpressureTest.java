package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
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
}
