package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A server whose heap runs out exits; it does not stay up without answering (ADR-002, section 4;
 * journal, 2026-12-22). The server is the production start script in its own process, with a small heap,
 * filled with committed values. Exit code 3 is the JVM's own for {@code -XX:+ExitOnOutOfMemoryError}: the
 * server's handler of fatal errors, which needs heap to run, would exit with 1 or not at all.
 */
@Tag("layer-independent") // names both layers itself: runs once, in :server:test
class OutOfMemoryExitTest {
    private static final Pattern LISTENING = Pattern.compile("listening on \\S*?:(\\d+) ");
    private static final int EXIT_ON_OUT_OF_MEMORY = 3;
    /** Four times the heap: the values cannot all fit. */
    private static final int MOST_VALUES = 256;

    @ParameterizedTest
    @EnumSource(ServerConfig.Layer.class)
    void theServerProcessExitsWhenItsHeapRunsOut(ServerConfig.Layer layer, @TempDir Path dir) throws Exception {
        Path script = Path.of(System.getProperty("strata.production.install"), "bin", "server");
        Path output = dir.resolve("server.log");
        ProcessBuilder start = new ProcessBuilder(script.toString(), "--port", "0", "--server", Main.layerName(layer),
                "--dir", dir.resolve("data").toString());
        start.environment().put("JAVA_HOME", System.getProperty("java.home"));
        start.environment().put("JAVA_OPTS", "-Xmx64m");
        Process server = start.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            int port = awaitPort(server, output);
            int sent = 0;
            try (RespClient c = new RespClient(new InetSocketAddress(InetAddress.getLoopbackAddress(), port))) {
                c.send("PING");
                assertEquals("+PONG\r\n", c.readText());
                byte[] value = new byte[1 << 20];
                while (sent < MOST_VALUES) {
                    c.sendRaw(RespClient.command(bytes("SET"), bytes("k" + sent), value));
                    sent++;
                    c.readText();
                }
            } catch (IOException | AssertionError ended) {
                // the connection ended with the server: what matters is how the process ended
            }
            assertTrue(sent > 0 && sent < MOST_VALUES, "the heap ran out while values were sent: " + sent);
            assertTrue(server.waitFor(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS),
                    "the process is still up after its heap ran out:\n" + Files.readString(output));
            assertEquals(EXIT_ON_OUT_OF_MEMORY, server.exitValue(), Files.readString(output));
            assertTrue(Files.readString(output).contains("java.lang.OutOfMemoryError"), Files.readString(output));
        } finally {
            server.destroyForcibly();
        }
    }

    /** The port in the server's own log, once it listens. */
    static int awaitPort(Process server, Path output) {
        int[] port = {0};
        TestServer.await("the server listens", () -> {
            try {
                Matcher m = LISTENING.matcher(Files.readString(output));
                if (m.find()) {
                    port[0] = Integer.parseInt(m.group(1));
                }
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            return port[0] != 0 || !server.isAlive();
        });
        assertTrue(port[0] != 0, "the server ended before it listened; see " + output);
        return port[0];
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
