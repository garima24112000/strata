package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The manual server's console drives the stage, and bad input never crashes it. */
class ManualConsoleTest {

    @Test
    void controlsWorkOverARealConnectionAndBadInputIsHarmless() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running())) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            ManualConsole console = new ManualConsole(t.stage, t.server, new PrintStream(text, true, StandardCharsets.UTF_8));
            for (String bad : new String[] {"frobnicate", "release x", "delay", "delay -", "fail 0", "", "   ", "é\u0000"}) {
                assertTrue(console.handle(bad), "the console keeps running after: " + bad);
            }
            assertTrue(console.handle("pause"));
            RespClient c = t.client();
            c.send("SET", "k", "v");
            assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
            assertTrue(console.handle("status"));
            assertEquals(0, c.available(), "held while paused");
            assertTrue(console.handle("release 1"));
            assertEquals("+OK\r\n", c.readText());
            c.send("SET", "k", "w");
            assertTrue(t.stage.awaitSubmitted(2, TestServer.LIMIT));
            assertTrue(console.handle("fail"));
            assertEquals("-UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown\r\n", c.readText());
            assertTrue(console.handle("fail 9"), "a second failure is refused, not a crash");
            assertTrue(console.handle("help"));
            assertFalse(console.handle("quit"));
            String out = text.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("unknown command 'frobnicate'; type help"), out);
            assertTrue(out.contains("not a number"), out);
            assertTrue(out.contains("refused: already failed from 2"), out);
            assertTrue(out.contains("committed through 1"), out);
        }
    }

    /** ADR-003, section 8's example: status shows the pending seq, the overlay key and both held replies. */
    @Test
    void statusShowsPendingSeqsOverlayKeysAndHeldRepliesPerConnection() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            ManualConsole console = new ManualConsole(t.stage, t.server, new PrintStream(text, true, StandardCharsets.UTF_8));
            RespClient a = t.client();
            a.send("SET", "k", "v2");
            assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
            RespClient b = t.client();
            b.send("GET", "k");
            TestServer.await("both executed", () -> t.executed() == 2);
            long idA = t.server.connections().get(0).id;
            long idB = t.server.connections().get(1).id;
            assertTrue(console.handle("status"));
            String out = text.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("pending seqs: 1\n"), out);
            assertTrue(out.contains("overlay: k -> seq 1 (2 bytes)\n"), out);
            assertTrue(out.contains("held replies: connection " + idA + ": 1, connection " + idB + ": 1\n"), out);
            assertTrue(console.handle("release 1"));
            assertEquals("+OK\r\n", a.readText());
            assertEquals("$2\r\nv2\r\n", b.readText());
            text.reset();
            assertTrue(console.handle("status"));
            out = text.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("pending seqs: none\noverlay: none\nheld replies: none\n"), out);
        }
    }
}
