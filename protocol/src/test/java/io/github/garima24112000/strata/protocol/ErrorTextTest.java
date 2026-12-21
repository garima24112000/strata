package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** ADR-008, section 9: the one helper through which client bytes enter error text. */
class ErrorTextTest {

    @Test
    void printableBytesStandForThemselves() {
        assertEquals("'GET'", ErrorText.show(bytes("GET")));
        assertEquals("' ~'", ErrorText.show(bytes(" ~")));
    }

    @Test
    void everythingElseIsEscaped() {
        assertEquals("'\\x0d\\x0a'", ErrorText.show(bytes("\r\n")));
        assertEquals("'\\x00\\x7f\\xff'", ErrorText.show((byte) 0, (byte) 0x7F, (byte) 0xFF));
        assertEquals("'a\\\\b'", ErrorText.show(bytes("a\\b")));
        assertEquals("'\\x27\\x22'", ErrorText.show(bytes("'\"")));
    }

    @Test
    void everyByteValueGivesPrintableAsciiAcceptedByError() {
        for (int i = 0; i < 256; i++) {
            String shown = ErrorText.show((byte) i);
            for (char c : shown.toCharArray()) {
                assertTrue(c >= 0x20 && c <= 0x7E, "byte " + i + " shown as " + shown);
            }
            ErrorText.error("ERR unknown command " + shown);
        }
    }

    @Test
    void atMost32BytesAreShown() {
        assertEquals("'" + "a".repeat(32) + "'", ErrorText.show(TestSupport.repeat('a', 32)));
        String capped = ErrorText.show(TestSupport.repeat('a', 1000));
        assertEquals("'" + "a".repeat(32) + "...'", capped);
        String worst = ErrorText.show(TestSupport.repeat('\0', 1000));
        assertEquals(2 + 32 * 4 + 3, worst.length());
    }

    /** ADR-009, section 5: option names are shown bare, as Redis does, but escaped and capped the same way. */
    @Test
    void showBareEscapesWithoutQuotes() {
        assertEquals("KEEPTTL", ErrorText.showBare(bytes("KEEPTTL")));
        assertEquals("a\\x0d\\x0a\\x27b", ErrorText.showBare(bytes("a\r\n'b")));
        assertEquals("a".repeat(32) + "...", ErrorText.showBare(TestSupport.repeat('a', 1000)));
        for (int i = 0; i < 256; i++) {
            ErrorText.error("ERR Unsupported option " + ErrorText.showBare((byte) i));
        }
    }

    @Test
    void errorRejectsTextThatIsNotPrintableAscii() {
        assertThrows(IllegalArgumentException.class, () -> ErrorText.error("ERR bad\r"));
        assertThrows(IllegalArgumentException.class, () -> ErrorText.error("ERR bad\n"));
        assertThrows(IllegalArgumentException.class, () -> ErrorText.error("ERR é"));
        assertThrows(IllegalArgumentException.class, () -> ErrorText.error("ERR \t"));
        assertArrayEquals(bytes("ERR ok"), ErrorText.error("ERR ok").toByteArray());
    }
}
