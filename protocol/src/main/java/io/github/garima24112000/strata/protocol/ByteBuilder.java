package io.github.garima24112000.strata.protocol;

import java.util.Arrays;

/** A growable byte array for lines and inline words. Starts empty, doubles, never shrinks below its use. */
final class ByteBuilder {
    private static final byte[] EMPTY = new byte[0];
    private static final int INITIAL_CAPACITY = 64;
    /** Larger buffers are dropped on {@link #clear()} so one long line does not pin memory. */
    private static final int KEEP_CAPACITY = 1024;

    private byte[] buf = EMPTY;
    private int length;

    void append(byte b) {
        if (length == buf.length) {
            long grown = Math.max(INITIAL_CAPACITY, 2L * buf.length);
            buf = Arrays.copyOf(buf, (int) Math.min(grown, RespLimits.MAX_ARRAY_SIZE));
        }
        buf[length++] = b;
    }

    int length() {
        return length;
    }

    byte[] toArray() {
        return Arrays.copyOf(buf, length);
    }

    void clear() {
        length = 0;
        if (buf.length > KEEP_CAPACITY) {
            buf = EMPTY;
        }
    }

    int capacity() {
        return buf.length;
    }
}
