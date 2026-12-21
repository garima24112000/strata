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
            ManualConsole console = new ManualConsole(t.stage, t.server, t.clock, new PrintStream(text, true, StandardCharsets.UTF_8));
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
            ManualConsole console = new ManualConsole(t.stage, t.server, t.clock, new PrintStream(text, true, StandardCharsets.UTF_8));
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

    /** ADR-009, section 14, step 5: the clock controls, the floor, {@code clock real} and {@code expire}. */
    @Test
    void clockAndExpireCommands() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running())) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            ManualConsole console = new ManualConsole(t.stage, t.server, t.clock, new PrintStream(text, true, StandardCharsets.UTF_8));
            for (String bad : new String[] {"clock advance", "clock back x", "clock sideways", "clock advance -5", "expire 0", "expire x"}) {
                assertTrue(console.handle(bad), "the console keeps running after: " + bad);
            }
            assertTrue(console.handle("clock freeze"));
            long frozen = t.clock.peek();
            RespClient a = t.client();
            a.send("SET", "t", "v", "EX", "10");
            assertEquals("+OK\r\n", a.readText());
            assertTrue(console.handle("clock advance 9000"));
            a.send("TTL", "t");
            assertEquals(":1\r\n", a.readText());
            assertTrue(console.handle("clock advance 1001"));
            a.send("GET", "t");
            assertEquals("$-1\r\n", a.readText());
            assertTrue(console.handle("clock back 5000"));
            a.send("GET", "t");
            assertEquals("$-1\r\n", a.readText(), "the floor keeps t expired");
            text.reset();
            assertTrue(console.handle("clock"));
            assertTrue(text.toString(StandardCharsets.UTF_8).contains("executor time " + (frozen + 10_001)), text.toString());
            text.reset();
            long before = System.currentTimeMillis();
            assertTrue(console.handle("clock real"));
            String real = text.toString(StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("stands still for (\\d+) ms").matcher(real);
            assertTrue(m.find(), real);
            long still = Long.parseLong(m.group(1));
            assertTrue(still > 0 && still <= frozen + 10_001 - before, real);
            a.send("SET", "e", "v", "PX", "1");
            assertEquals("+OK\r\n", a.readText());
            text.reset();
            assertTrue(console.handle("status"));
            assertTrue(text.toString(StandardCharsets.UTF_8).contains("keys with an expiry (volatile set): 1"), "t went at its expired GET (lazy expiry); e is left: " + text);
            text.reset();
            assertTrue(console.handle("expire 3"));
            assertTrue(text.toString(StandardCharsets.UTF_8).contains("3 slice(s): examined "), text.toString());
            String out = text.toString(StandardCharsets.UTF_8);
            assertFalse(out.contains("Exception"), out);
        }
    }
}
