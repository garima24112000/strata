package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/** ADR-002, section 7: 127.0.0.1 by default; any other address logs a warning. */
class ListenAddressTest {

    @Test
    void defaultIsLoopbackPort6380() {
        ServerConfig d = ServerConfig.defaults();
        assertEquals("127.0.0.1", d.bind().getHostAddress());
        assertEquals(6380, d.port());
    }

    @Test
    void defaultListenerIsBoundToLoopbackWithoutAWarning() throws Exception {
        try (TestServer t = new TestServer()) {
            assertEquals("127.0.0.1", t.server.address().getAddress().getHostAddress());
            assertFalse(t.log.contains("beyond this machine"));
        }
    }

    @Test
    void anotherAddressIsUsedAndWarnedAbout() throws Exception {
        ServerConfig config = ServerConfig.defaults().withBind(InetAddress.getByName("0.0.0.0"));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            assertTrue(t.server.address().getAddress().isAnyLocalAddress());
            assertTrue(t.log.contains("WARN listening on 0.0.0.0, beyond this machine: Strata has no authentication"), t.log.lines().toString());
        }
    }
}
