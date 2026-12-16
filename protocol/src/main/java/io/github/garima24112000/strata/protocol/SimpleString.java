package io.github.garima24112000.strata.protocol;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** RESP2 simple string. Holds bytes, never CR or LF. Equality compares contents. */
public final class SimpleString implements RespValue {
    private final byte[] bytes;

    private SimpleString(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Copies {@code bytes}; rejects CR and LF. */
    public static SimpleString of(byte[] bytes) {
        byte[] copy = bytes.clone();
        Bytes.requireNoCrLf(copy, "simple string");
        return new SimpleString(copy);
    }

    /** From ASCII text (for tests and fixed replies); rejects non-ASCII characters, CR and LF. */
    public static SimpleString ofAscii(String text) {
        byte[] copy = Bytes.ascii(text);
        Bytes.requireNoCrLf(copy, "simple string");
        return new SimpleString(copy);
    }

    /** Takes ownership of an array nobody else will touch and that holds no CR or LF (parser only). */
    static SimpleString owned(byte[] bytes) {
        return new SimpleString(bytes);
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
        return o instanceof SimpleString other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "SimpleString[" + ErrorText.escape(bytes, 64) + "]";
    }
}
