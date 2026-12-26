package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The production main: options, and the warning when nothing is saved. The log itself: {@link LogDirectoryEndToEndTest}. */
@Tag("layer-independent") // tests Main's options; each server it starts names its layer: runs once, in :server:test
class MainTest {
    @TempDir
    Path directory;

    /** With a log directory of this test's own: the default one is in the working directory. */
    private ServerConfig here(ServerConfig config) {
        return config.withPort(0).withPersistence(config.persistence().withDirectory(directory.resolve("data")));
    }

    @Test
    void optionsAreParsed() {
        ServerConfig c = Main.parse(new String[] {"--port", "7000", "--bind", "127.0.0.2"});
        assertEquals(7000, c.port());
        assertEquals("127.0.0.2", c.bind().getHostAddress());
        assertEquals(ServerConfig.defaults(), Main.parse(new String[0]));
        assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {"--port"}));
        assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {"--port", "x"}));
        assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {"--verbose", "1"}));
    }

    /** ADR-004: the safe level is the one a server gets by doing nothing. */
    @Test
    void persistenceOptionsAreParsed() {
        Persistence none = Main.parse(new String[0]).persistence();
        assertEquals(new Persistence(Persistence.Durability.ALWAYS, Path.of("strata-data"), 8L << 30, 64L << 20), none);
        assertEquals(new Persistence(Persistence.Durability.NONE, Path.of("/x/y"), 1000, 64L << 20),
                Main.parse(new String[] {"--dir", "/x/y", "--durability", "none", "--max-disk-bytes", "1000"}).persistence());
        assertEquals(none, Main.parse(new String[] {"--durability", "always"}).persistence());
        assertEquals(none.withDurability(Persistence.Durability.EVERYSEC),
                Main.parse(new String[] {"--durability", "everysec"}).persistence());
        for (String[] wrong : new String[][] {{"--durability", "sometimes"}, {"--durability", "EVERYSEC"}, {"--max-disk-bytes", "0"},
                {"--max-disk-bytes", "8g"}, {"--dir"}, {"--dir", "a\0b"}}) {
            assertThrows(IllegalArgumentException.class, () -> Main.parse(wrong), String.join(" ", wrong));
        }
    }

    /** The crash harness sets the size of a log file in code. Nobody can on the command line, also not of the installed server. */
    @Test
    void theSizeOfALogFileIsNotAnOption() throws Exception {
        for (String name : List.of("--segment-bytes", "--log-segment-bytes", "--segment-size")) {
            assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {name, "2000"}), name);
        }
        assertFalse(Main.USAGE.contains("segment"), Main.USAGE);
        Path output = directory.resolve("out.txt");
        ProcessBuilder start = new ProcessBuilder(Path.of(System.getProperty("strata.production.install"), "bin", "server").toString(),
                "--port", "0", "--dir", directory.resolve("data").toString(), "--segment-bytes", "2000");
        start.environment().put("JAVA_HOME", System.getProperty("java.home"));
        Process server = start.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(server.waitFor(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS), "it started");
        } finally {
            server.destroyForcibly();
        }
        assertEquals(2, server.exitValue(), Files.readString(output));
        assertTrue(Files.readString(output).startsWith("unknown option: --segment-bytes"), Files.readString(output));
        assertTrue(Files.notExists(directory.resolve("data")));
    }

    /** ADR-001, section 6: the event loop is the default; nothing on the command line selects it. */
    @Test
    void theDefaultServerIsTheEventLoop() throws Exception {
        assertEquals(ServerConfig.Layer.EVENT_LOOP, ServerConfig.defaults().connectionLayer());
        ServerConfig parsed = Main.parse(new String[0]);
        assertEquals(ServerConfig.Layer.EVENT_LOOP, parsed.connectionLayer());
        assertTrue(Main.USAGE.contains("--server event-loop)"), Main.USAGE);
        RecordingLog log = new RecordingLog();
        StrataServer server = Main.start(here(parsed), log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            assertTrue(server.layer() instanceof EventLoop, "the server started with no options runs the event loop");
            c.send("SET", "k", "v");
            assertEquals("+OK\r\n", c.readText());
        } finally {
            server.close();
        }
        assertTrue(log.contains("connection layer: event-loop"), log.lines().toString());
        assertTrue(server.awaitIdle(TestServer.LIMIT), server.creditSnapshot().toString());
    }

    @Test
    void serverOptionChoosesTheConnectionLayer() throws Exception {
        assertEquals(ServerConfig.Layer.EVENT_LOOP, Main.parse(new String[] {"--server", "event-loop"}).connectionLayer());
        ServerConfig threads = Main.parse(new String[] {"--server", "threads"});
        assertEquals(ServerConfig.Layer.THREADS, threads.connectionLayer());
        assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {"--server", "fibers"}));
        RecordingLog log = new RecordingLog();
        StrataServer server = Main.start(here(threads), log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            assertTrue(server.layer() == ThreadConnection.LAYER, "--server threads runs the virtual-thread server");
            c.send("SET", "k", "v");
            assertEquals("+OK\r\n", c.readText());
        } finally {
            server.close();
        }
        assertTrue(log.contains("connection layer: threads"), log.lines().toString());
        assertTrue(server.awaitIdle(TestServer.LIMIT), server.creditSnapshot().toString());
    }

    @Test
    void withoutDurabilityStartWarnsThatNothingIsSavedAndServes() throws Exception {
        for (ServerConfig.Layer layer : ServerConfig.Layer.values()) {
            RecordingLog log = new RecordingLog();
            StrataServer server = Main.start(here(Main.parse(new String[] {"--durability", "none"})).withConnectionLayer(layer), log, cause -> { });
            try (RespClient c = new RespClient(server.address())) {
                c.send("SET", "k", "v");
                assertEquals("+OK\r\n", c.readText());
            } finally {
                server.close();
            }
            assertTrue(log.contains("WARN NOTHING IS SAVED"), layer + ": " + log.lines());
            assertTrue(log.contains("connection layer: " + Main.layerName(layer)), layer + ": " + log.lines());
            assertTrue(server.awaitIdle(TestServer.LIMIT), layer + ": " + server.creditSnapshot());
            assertTrue(Files.notExists(directory.resolve("data")), "no log directory was made");
        }
    }
}
