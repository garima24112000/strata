package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The production main: options, and the warning that nothing is persisted. */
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
    void startWarnsThatNothingIsPersistedAndServes() throws Exception {
        RecordingLog log = new RecordingLog();
        StrataServer server = Main.start(ServerConfig.defaults().withPort(0), log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            c.send("SET", "k", "v");
            assertEquals("+OK\r\n", c.readText());
        } finally {
            server.close();
        }
        assertTrue(log.contains("WARN Strata persists nothing yet"), log.lines().toString());
        assertTrue(server.awaitIdle(TestServer.LIMIT), server.creditSnapshot().toString());
    }
}
