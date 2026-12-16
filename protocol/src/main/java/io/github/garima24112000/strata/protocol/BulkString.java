package io.github.garima24112000.strata.protocol;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** RESP2 bulk string. Holds any bytes, including CR and LF. Equality compares contents. */
public final class BulkString implements RespValue {
    private final byte[] bytes;

    private BulkString(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Copies {@code bytes}. */
    public static BulkString of(byte[] bytes) {
        return new BulkString(bytes.clone());
    }

    /** From ASCII text (for tests and fixed replies); rejects non-ASCII characters. */
    public static BulkString ofAscii(String text) {
        return new BulkString(Bytes.ascii(text));
    }

    /** Takes ownership of an array nobody else will touch (parser only). */
    static BulkString owned(byte[] bytes) {
        return new BulkString(bytes);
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
        return o instanceof BulkString other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "BulkString[" + ErrorText.escape(bytes, 64) + "]";
    }
}
