package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.IntegerValue;
import io.github.garima24112000.strata.protocol.NullArray;
import io.github.garima24112000.strata.protocol.NullBulkString;
import io.github.garima24112000.strata.protocol.RespEncoder;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.protocol.SimpleString;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * An engine {@link Result} to RESP2 bytes (ADR-002, section 2). Encoding runs on connection
 * threads, never on the executor.
 *
 * <p>A bulk reply is written as its header, the value's own array and CRLF: the value is never
 * copied into a buffer sized by it, so a 64 MiB value costs no 64 MiB copy (values are never changed
 * once stored; ADR-003, section 1a). An array reply is streamed element by element through a
 * {@link Cursor} (ADR-009, section 7a): no buffer is ever sized by a whole reply, and every length
 * of a whole reply is a {@code long}. Every other reply goes through {@link RespEncoder}.
 */
public final class ReplyCodec {
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] NIL = {'$', '-', '1', '\r', '\n'};

    private ReplyCodec() {
    }

    /**
     * The payload length used for output credit (ADR-002, section 4): the bytes the reply carries.
     * For an array it is the whole encoded length, so a million nils count about 5 MB, not 0 (ADR-009,
     * section 7a).
     */
    public static long payloadLength(Result result) {
        return switch (result) {
            case Result.Status s -> s.text().length();
            case Result.Err e -> e.text().length();
            case Result.Bulk b -> b.value().length;
            case Result.Int i -> Long.toString(i.value()).length();
            case Result.Nil n -> 0;
            case Result.NilArray n -> 0;
            case Result.Array a -> encodedLength(a);
        };
    }

    /**
     * The reply as a RESP value. Bulk values are copied, so this is for small replies and tests
     * only; the connection layers never call it for a bulk or an array reply.
     */
    public static RespValue toResp(Result result) {
        return switch (result) {
            case Result.Status s -> SimpleString.ofAscii(s.text());
            case Result.Err e -> ErrorText.error(e.text());
            case Result.Bulk b -> BulkString.of(b.value());
            case Result.Int i -> new IntegerValue(i.value());
            case Result.Nil n -> NullBulkString.INSTANCE;
            case Result.NilArray n -> NullArray.INSTANCE;
            case Result.Array a -> {
                List<RespValue> elements = new ArrayList<>(a.size());
                for (byte[] v : a.values()) {
                    elements.add(v == null ? NullBulkString.INSTANCE : BulkString.of(v));
                }
                yield ArrayValue.of(elements);
            }
        };
    }

    /** Whether the reply's payload is written from its own array rather than through a buffer. */
    static boolean isLargeBulk(Result result, int threshold) {
        return result instanceof Result.Bulk b && b.value().length > threshold;
    }

    /** The bulk header {@code $<length>\r\n}. */
    static byte[] bulkHeader(int length) {
        return ("$" + length + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    static ByteBuffer crlf() {
        return ByteBuffer.wrap(CRLF);
    }

    /** Exact encoded size, as a {@code long}: an array reply can exceed 2 GiB. */
    static long encodedLength(Result result) {
        return switch (result) {
            case Result.Bulk b -> elementLength(b.value());
            case Result.Array a -> encodedLength(a);
            default -> RespEncoder.encodedLength(toResp(result));
        };
    }

    private static long encodedLength(Result.Array a) {
        long total = 1 + digits(a.size()) + 2; // *<n>\r\n
        for (byte[] v : a.values()) {
            total += elementLength(v);
        }
        return total;
    }

    /** One bulk element's encoded size: {@code $-1\r\n} for nil, else header, bytes and CRLF. */
    private static long elementLength(byte[] value) {
        return value == null ? NIL.length : 1 + digits(value.length) + 2 + (long) value.length + 2;
    }

    private static int digits(long n) {
        int d = 1;
        while (n >= 10) {
            n /= 10;
            d++;
        }
        return d;
    }

    /**
     * Writes the whole reply into {@code out}, which must have {@link #encodedLength} bytes of room.
     * For replies that fit in the connection's buffer; longer ones are written through a {@link Cursor}.
     */
    static void encode(Result result, ByteBuffer out) {
        if (result instanceof Result.Bulk || result instanceof Result.Array) {
            if (!new Cursor(result).copyInto(out)) {
                throw new java.nio.BufferOverflowException();
            }
        } else {
            RespEncoder.encode(toResp(result), out);
        }
    }

    /** The reply as a new array: for tests and the manual server only, never on a connection's path. */
    public static byte[] encode(Result result) {
        ByteBuffer out = ByteBuffer.allocate(Math.toIntExact(encodedLength(result)));
        encode(result, out);
        return out.array();
    }

    /**
     * A position in one reply's byte stream, for replies written a piece at a time (ADR-009, section
     * 7a). The reply is a sequence of parts, produced as they are reached: for an array its header,
     * then per element either {@code $-1\r\n} or a bulk header, the stored value's own array and
     * CRLF; for a bulk the same three parts; any other reply is one small encoded part. Nothing is
     * allocated in proportion to the reply: one small header array per element at most, and the
     * value arrays are the store's.
     *
     * <p>A writer that can send an array to the socket without copying it asks {@link
     * #largeBodyNext} before each copy; the event loop copies every part into its staging buffer.
     */
    static final class Cursor {
        private final byte[][] elements; // the array's elements, or one bulk value, or null
        /** The next element to start; -1 before an array's header. */
        private int next;
        /** The part being copied, and how far. */
        private byte[] part;
        private int offset;
        /** The current element's value, still to be copied after its header (null when none). */
        private byte[] body;
        private boolean bodyIsCurrent;
        private boolean crlfDue;

        Cursor(Result result) {
            switch (result) {
                case Result.Array a -> {
                    elements = a.values();
                    next = -1;
                }
                case Result.Bulk b -> {
                    elements = new byte[][] {b.value()};
                    next = 0;
                }
                default -> {
                    elements = null;
                    part = RespEncoder.encode(toResp(result));
                }
            }
        }

        /** Copies as much as fits into {@code out}; true when the whole reply has been copied. */
        boolean copyInto(ByteBuffer out) {
            return copyInto(out, Integer.MAX_VALUE);
        }

        /**
         * Copies as much as fits into {@code out}, but stops before a value longer than {@code
         * largeBody} (then {@link #largeBodyNext} returns it). True when the whole reply has been copied.
         */
        boolean copyInto(ByteBuffer out, int largeBody) {
            while (out.hasRemaining()) {
                if (part == null) {
                    if (bodyIsCurrent && body.length > largeBody) {
                        return false;
                    }
                    if (!advance()) {
                        return true;
                    }
                }
                int n = Math.min(out.remaining(), part.length - offset);
                out.put(part, offset, n);
                offset += n;
                if (offset == part.length) {
                    part = null;
                    offset = 0;
                }
            }
            return part == null && done();
        }

        /**
         * If the next bytes are a value longer than {@code threshold} that has not been started,
         * returns it and moves past it: the caller writes it straight from the array. Else null.
         */
        byte[] largeBodyNext(int threshold) {
            if (part != null || !bodyIsCurrent || body.length <= threshold) {
                return null;
            }
            byte[] value = body;
            body = null;
            bodyIsCurrent = false;
            crlfDue = true;
            return value;
        }

        /** Whether every part has been copied. */
        boolean done() {
            return part == null && !bodyIsCurrent && !crlfDue && (elements == null || next >= elements.length);
        }

        /** Makes the next part current; false when there is none. */
        private boolean advance() {
            if (bodyIsCurrent) {
                part = body;
                body = null;
                bodyIsCurrent = false;
                crlfDue = true;
            } else if (crlfDue) {
                part = CRLF;
                crlfDue = false;
            } else if (elements == null || next >= elements.length) {
                return false;
            } else if (next == -1) {
                part = ("*" + elements.length + "\r\n").getBytes(StandardCharsets.US_ASCII);
                next = 0;
            } else {
                byte[] value = elements[next++];
                if (value == null) {
                    part = NIL;
                } else {
                    part = bulkHeader(value.length);
                    body = value;
                    bodyIsCurrent = true;
                }
            }
            if (part.length == 0) { // an empty value: nothing to copy, go on
                part = null;
                return advance();
            }
            return true;
        }
    }
}
