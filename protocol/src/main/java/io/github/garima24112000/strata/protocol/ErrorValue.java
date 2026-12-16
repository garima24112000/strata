package io.github.garima24112000.strata.protocol;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * RESP2 simple error. Holds bytes, never CR or LF. Equality compares contents. To build one from
 * text that includes client input, use {@link ErrorText}.
 */
public final class ErrorValue implements RespValue {
    private final byte[] bytes;

    private ErrorValue(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Copies {@code bytes}; rejects CR and LF. */
    public static ErrorValue of(byte[] bytes) {
        byte[] copy = bytes.clone();
        Bytes.requireNoCrLf(copy, "error");
        return new ErrorValue(copy);
    }

    /** From ASCII text (for tests and fixed replies); rejects non-ASCII characters, CR and LF. */
    public static ErrorValue ofAscii(String text) {
        byte[] copy = Bytes.ascii(text);
        Bytes.requireNoCrLf(copy, "error");
        return new ErrorValue(copy);
    }

    /** Takes ownership of an array nobody else will touch and that holds no CR or LF. */
    static ErrorValue owned(byte[] bytes) {
        return new ErrorValue(bytes);
    }

    /** The internal array; callers in this package must not modify it. */
    byte[] internalBytes() {
        return bytes;
    }

    public int length() {
        return bytes.length;
    }

    /** A copy of the bytes. */
    public byte[] toByteArray() {
        return bytes.clone();
    }

    public ByteBuffer asReadOnlyBuffer() {
        return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ErrorValue other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "ErrorValue[" + ErrorText.escape(bytes, 64) + "]";
    }
}
