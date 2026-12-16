package io.github.garima24112000.strata.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Shared helpers for protocol tests. */
final class TestSupport {
    private TestSupport() {
    }

    /** Each char of {@code s} becomes one byte (ISO-8859-1), so "\r\n\0" mean what they say. */
    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    static byte[] repeat(char c, int n) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) c);
        return b;
    }

    static RespLimits limits(int bulk, int count, long value, int depth, int line) {
        return new RespLimits(bulk, count, value, depth, line);
    }

    static RespLimits withLine(int line) {
        RespLimits d = RespLimits.defaults();
        return limits(d.maxBulkLength(), d.maxArrayCount(), d.maxValueBytes(), d.maxDepth(), line);
    }

    static RespLimits withDepth(int depth) {
        RespLimits d = RespLimits.defaults();
        return limits(d.maxBulkLength(), d.maxArrayCount(), d.maxValueBytes(), depth, d.maxLineLength());
    }

    static RespLimits withValueBytes(long value) {
        RespLimits d = RespLimits.defaults();
        return limits(d.maxBulkLength(), d.maxArrayCount(), value, d.maxDepth(), d.maxLineLength());
    }

    static BulkString bulk(String ascii) {
        return BulkString.ofAscii(ascii);
    }

    static ArrayValue command(String... words) {
        List<RespValue> items = new ArrayList<>();
        for (String w : words) {
            items.add(bulk(w));
        }
        return ArrayValue.of(items);
    }

    /** What a parser did with a stream: values, then an error or a partial value or neither. */
    record Outcome(List<RespValue> values, Kind errorKind, long errorOffset, boolean partial) {
    }

    /**
     * Feeds {@code pieces} in order. Each piece is copied into one reused scratch array, which is
     * overwritten after the piece, so a value that still referred to its input would change.
     */
    static Outcome run(RespParser parser, List<byte[]> pieces) {
        int max = pieces.stream().mapToInt(p -> p.length).max().orElse(0);
        byte[] scratch = new byte[max];
        List<RespValue> values = new ArrayList<>();
        for (byte[] piece : pieces) {
            System.arraycopy(piece, 0, scratch, 0, piece.length);
            ByteBuffer buf = ByteBuffer.wrap(scratch, 0, piece.length);
            try {
                RespValue v;
                while ((v = parser.next(buf)) != null) {
                    values.add(v);
                }
            } catch (RespProtocolException e) {
                assertEquals(e.offset(), parser.offset(), "parser offset after failure");
                return new Outcome(values, e.kind(), e.offset(), false);
            } finally {
                Arrays.fill(scratch, (byte) 0xA5);
            }
            assertEquals(0, buf.remaining(), "next returned null without consuming the whole piece");
        }
        return new Outcome(values, null, -1, parser.hasPartialValue());
    }

    static Outcome runWhole(RespParser parser, byte[] input) {
        return run(parser, List.of(input));
    }

    /** Parses {@code input} in one piece and expects exactly one value and nothing left over. */
    static RespValue parseOne(RespParser parser, byte[] input) throws RespProtocolException {
        ByteBuffer buf = ByteBuffer.wrap(input);
        RespValue v = parser.next(buf);
        assertEquals(input.length, buf.position(), "value should end at the end of the input");
        assertTrue(!parser.hasPartialValue(), "no partial value expected");
        return v;
    }

    /**
     * Parses {@code input} in one piece and expects an error of {@code kind} at {@code offset}.
     * Also checks that the buffer is left at the bad byte and that the reason makes a valid reply.
     */
    static RespProtocolException assertError(RespParser parser, byte[] input, Kind kind, long offset) {
        ByteBuffer buf = ByteBuffer.wrap(input);
        RespProtocolException e = assertThrows(RespProtocolException.class, () -> {
            while (parser.next(buf) != null) {
                // drain values before the error
            }
        });
        assertEquals(kind, e.kind(), e.getMessage());
        assertEquals(offset, e.offset(), e.getMessage());
        assertEquals(offset, buf.position(), "buffer position should be at the bad byte");
        e.toReply(); // throws if the reason is not printable ASCII
        return e;
    }
}
