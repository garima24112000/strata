package io.github.garima24112000.strata.protocol;

import java.nio.charset.StandardCharsets;

/** Byte helpers shared by the value types. */
final class Bytes {
    private Bytes() {
    }

    static void requireNoCrLf(byte[] bytes, String what) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\r' || bytes[i] == '\n') {
                throw new IllegalArgumentException(what + " must not contain CR or LF (byte " + i + ")");
            }
        }
    }

    /** ASCII text to bytes; rejects any character above 0x7F instead of replacing it. */
    static byte[] ascii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                throw new IllegalArgumentException("not ASCII at index " + i);
            }
        }
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
