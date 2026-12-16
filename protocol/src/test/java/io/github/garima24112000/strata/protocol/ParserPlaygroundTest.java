package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The manual-test playground: its escapes, and what it prints for the README's examples. */
class ParserPlaygroundTest {

    private static String session(String... lines) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ParserPlayground p = new ParserPlayground(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        for (String line : lines) {
            if (!p.handle(line)) {
                break;
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void escapesBecomeBytes() {
        assertArrayEquals(bytes("a\r\n\0\t\\ÿ%"), ParserPlayground.unescape("a\\r\\n\\0\\t\\\\\\xff\\x25"));
        assertArrayEquals(new byte[0], ParserPlayground.unescape(""));
        assertThrows(IllegalArgumentException.class, () -> ParserPlayground.unescape("\\q"));
        assertThrows(IllegalArgumentException.class, () -> ParserPlayground.unescape("\\x4"));
        assertThrows(IllegalArgumentException.class, () -> ParserPlayground.unescape("\\xzz"));
        assertThrows(IllegalArgumentException.class, () -> ParserPlayground.unescape("ends in \\"));
        assertThrows(IllegalArgumentException.class, () -> ParserPlayground.unescape("€"));
    }

    @Test
    void aCommandInThreePiecesShowsStateThenTheValue() {
        String out = session("*3\\r\\n$3\\r\\nSET\\r\\n$3", "\\r\\nkey\\r", "\\n$5\\r\\nvalue\\r\\n");
        assertTrue(out.contains("state: NUM (number so far 3, 1 digits); open arrays (outermost first): 1 of 3"), out);
        assertTrue(out.contains("state: BULK_LF (payload 3 of 3 bytes); open arrays (outermost first): 1 of 3"), out);
        assertTrue(out.contains("value: array(3) [bulk \"SET\", bulk \"key\", bulk \"value\"]"), out);
        assertTrue(out.contains("consumed: 12 of 12 bytes of this piece, 33 in total"), out);
        assertTrue(out.contains("partial value waiting: no"), out);
    }

    @Test
    void anErrorShowsKindOffsetAndTheReply() {
        String out = session("*1\\r\\n$-1\\r\\n");
        assertTrue(out.contains("error: BAD_LENGTH at offset 5 (invalid bulk length)"), out);
        assertTrue(out.contains("reply: -ERR Protocol error: invalid bulk length\\x0d\\x0a"), out);
        assertTrue(out.contains("consumed: 5 of 9 bytes"), out);
    }

    @Test
    void modesSwitchAndReset() {
        String out = session("%reply", ":-42\\r\\n+OK\\r\\n", "%request", ":-42\\r\\n");
        assertTrue(out.contains("Mode REPLY"), out);
        assertTrue(out.contains("value: integer -42"), out);
        assertTrue(out.contains("value: simple \"OK\""), out);
        assertTrue(out.contains("Mode REQUEST"), out);
        assertTrue(out.contains("value: array(1) [bulk \":-42\"]"), out);
        assertFalse(session("%quit", "PING\\r\\n").contains("piece 1"));
        assertEquals(1, session("PING\\r\\n", "%reset", "%help").split("Mode REQUEST", -1).length - 1);
    }
}
