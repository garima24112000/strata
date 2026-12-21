package io.github.garima24112000.strata.protocol;

import java.nio.charset.StandardCharsets;

/**
 * The one way client bytes enter error text (ADR-008, section 9). Error replies must never carry
 * raw client bytes: a CR or LF would break the reply's framing, and {@link ErrorValue} rejects them.
 */
public final class ErrorText {
    /** At most this many client bytes are shown; longer input ends in {@code ...}. */
    public static final int MAX_SHOWN_BYTES = 32;

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private ErrorText() {
    }

    /**
     * Client bytes as quoted, printable ASCII: bytes 0x20 to 0x7E stand for themselves, except
     * {@code \} (written {@code \\}) and the quotes {@code '} and {@code "} (written {@code \x27}
     * and {@code \x22}); every other byte is written {@code \xHH}. At most {@link #MAX_SHOWN_BYTES}
     * bytes are shown, then {@code ...}. Example: a CR is shown as {@code '\x0d'}.
     */
    public static String show(byte... clientBytes) {
        return "'" + escape(clientBytes, MAX_SHOWN_BYTES) + "'";
    }

    /**
     * Client bytes escaped as {@link #show} does, without the quotes: for error texts where Redis
     * prints the client's word bare ({@code ERR Unsupported option FOO}, ADR-009, section 5).
     */
    public static String showBare(byte... clientBytes) {
        return escape(clientBytes, MAX_SHOWN_BYTES);
    }

    /** An error value from text that must be printable ASCII (0x20 to 0x7E); anything else is rejected. */
    public static ErrorValue error(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new IllegalArgumentException(
                        "error text must be printable ASCII; found U+" + String.format("%04X", (int) c) + " at index " + i);
            }
        }
        return ErrorValue.owned(text.getBytes(StandardCharsets.US_ASCII));
    }

    static String escape(byte[] bytes, int maxShown) {
        int shown = Math.min(bytes.length, maxShown);
        StringBuilder out = new StringBuilder(shown * 4 + 3);
        for (int i = 0; i < shown; i++) {
            int c = bytes[i] & 0xFF;
            if (c == '\\') {
                out.append("\\\\");
            } else if (c >= 0x20 && c <= 0x7E && c != '\'' && c != '"') {
                out.append((char) c);
            } else {
                out.append("\\x").append(HEX[c >>> 4]).append(HEX[c & 0xF]);
            }
        }
        if (bytes.length > shown) {
            out.append("...");
        }
        return out.toString();
    }
}
