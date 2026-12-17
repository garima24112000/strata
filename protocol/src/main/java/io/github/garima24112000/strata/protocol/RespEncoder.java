package io.github.garima24112000.strata.protocol;

import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Writes RESP2 values in canonical form (ADR-008, sections 3 and 10). Never recurses: nested
 * arrays are walked with an explicit stack of iterators, so Java stack use does not grow with depth.
 */
public final class RespEncoder {
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] NULL_BULK = {'$', '-', '1', '\r', '\n'};
    private static final byte[] NULL_ARRAY = {'*', '-', '1', '\r', '\n'};

    private RespEncoder() {
    }

    /** Exact number of bytes {@link #encode} writes. A long: a value can exceed 2 GiB. */
    public static long encodedLength(RespValue value) {
        long[] total = {0};
        walk(value, v -> total[0] += itemLength(v));
        return total[0];
    }

    /**
     * Writes {@code value} at {@code out}'s position.
     *
     * @throws BufferOverflowException if {@code out} has less room than {@link #encodedLength};
     *     nothing is written in that case
     */
    public static void encode(RespValue value, ByteBuffer out) {
        if (encodedLength(value) > out.remaining()) {
            throw new BufferOverflowException();
        }
        walk(value, v -> write(v, out));
    }

    /** The encoding as a new array; {@link IllegalArgumentException} if it cannot fit in one. */
    public static byte[] encode(RespValue value) {
        long length = encodedLength(value);
        if (length > RespLimits.MAX_ARRAY_SIZE) {
            throw new IllegalArgumentException("encoding is " + length + " bytes; too large for one array");
        }
        byte[] bytes = new byte[(int) length];
        encode(value, ByteBuffer.wrap(bytes));
        return bytes;
    }

    private interface Visitor {
        void visit(RespValue value);
    }

    /** Pre-order walk: each array's header, then its elements. */
    private static void walk(RespValue root, Visitor visitor) {
        ArrayDeque<Iterator<RespValue>> open = new ArrayDeque<>();
        RespValue current = root;
        while (true) {
            visitor.visit(current);
            if (current instanceof ArrayValue array && array.size() > 0) {
                open.push(array.elements().iterator());
            }
            while (!open.isEmpty() && !open.peek().hasNext()) {
                open.pop();
            }
            if (open.isEmpty()) {
                return;
            }
            current = open.peek().next();
        }
    }

    /** Bytes for one value, not counting an array's elements. */
    private static long itemLength(RespValue value) {
        return switch (value) {
            case SimpleString s -> 3L + s.length();
            case ErrorValue e -> 3L + e.length();
            case IntegerValue i -> 3L + decimalLength(i.value());
            case BulkString b -> 5L + decimalLength(b.length()) + b.length();
            case NullBulkString n -> NULL_BULK.length;
            case ArrayValue a -> 3L + decimalLength(a.size());
            case NullArray n -> NULL_ARRAY.length;
        };
    }

    private static void write(RespValue value, ByteBuffer out) {
        switch (value) {
            case SimpleString s -> line(out, (byte) '+', s.internalBytes());
            case ErrorValue e -> line(out, (byte) '-', e.internalBytes());
            case IntegerValue i -> header(out, (byte) ':', i.value());
            case BulkString b -> {
                header(out, (byte) '$', b.length());
                out.put(b.internalBytes());
                out.put(CRLF);
            }
            case NullBulkString n -> out.put(NULL_BULK);
            case ArrayValue a -> header(out, (byte) '*', a.size());
            case NullArray n -> out.put(NULL_ARRAY);
        }
    }

    private static void line(ByteBuffer out, byte type, byte[] text) {
        out.put(type);
        out.put(text);
        out.put(CRLF);
    }

    private static void header(ByteBuffer out, byte type, long number) {
        out.put(type);
        out.put(Long.toString(number).getBytes(StandardCharsets.US_ASCII));
        out.put(CRLF);
    }

    static int decimalLength(long n) {
        if (n == Long.MIN_VALUE) {
            return 20;
        }
        int length = n < 0 ? 2 : 1;
        long m = Math.abs(n);
        while (m >= 10) {
            m /= 10;
            length++;
        }
        return length;
    }
}
