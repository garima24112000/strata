package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The production main: options, and the warning that nothing is persisted. */
@Tag("layer-independent") // tests Main's options; each server it starts names its layer: runs once, in :server:test
class MainTest {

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

    @Test
    void serverOptionChoosesTheConnectionLayer() throws Exception {
        assertEquals(ServerConfig.Layer.THREADS, Main.parse(new String[0]).connectionLayer());
        assertEquals(ServerConfig.Layer.THREADS, Main.parse(new String[] {"--server", "threads"}).connectionLayer());
        ServerConfig loop = Main.parse(new String[] {"--server", "event-loop"});
        assertEquals(ServerConfig.Layer.EVENT_LOOP, loop.connectionLayer());
        assertThrows(IllegalArgumentException.class, () -> Main.parse(new String[] {"--server", "fibers"}));
        RecordingLog log = new RecordingLog();
        StrataServer server = Main.start(loop.withPort(0), log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            c.send("SET", "k", "v");
            assertEquals("+OK\r\n", c.readText());
        } finally {
            server.close();
        }
        assertTrue(log.contains("connection layer: event-loop"), log.lines().toString());
        assertTrue(server.awaitIdle(TestServer.LIMIT), server.creditSnapshot().toString());
    }

    @Test
    void startWarnsThatNothingIsPersistedAndServes() throws Exception {
        for (ServerConfig.Layer layer : ServerConfig.Layer.values()) {
            RecordingLog log = new RecordingLog();
            StrataServer server = Main.start(ServerConfig.defaults().withPort(0).withConnectionLayer(layer), log, cause -> { });
            try (RespClient c = new RespClient(server.address())) {
                c.send("SET", "k", "v");
                assertEquals("+OK\r\n", c.readText());
            } finally {
                server.close();
            }
            assertTrue(log.contains("WARN Strata persists nothing yet"), layer + ": " + log.lines());
            assertTrue(log.contains("connection layer: " + Main.layerName(layer)), layer + ": " + log.lines());
            assertTrue(server.awaitIdle(TestServer.LIMIT), layer + ": " + server.creditSnapshot());
        }
    }
}
