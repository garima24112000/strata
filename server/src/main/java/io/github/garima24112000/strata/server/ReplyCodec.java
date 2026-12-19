package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.IntegerValue;
import io.github.garima24112000.strata.protocol.NullBulkString;
import io.github.garima24112000.strata.protocol.RespEncoder;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.protocol.SimpleString;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * An engine {@link Result} to RESP2 bytes (ADR-002, section 2). Encoding runs on connection
 * threads, never on the executor.
 *
 * <p>A bulk reply is written as its header, the value's own array and CRLF: the value is never
 * copied into an output buffer, so a 64 MiB value costs no 64 MiB copy (values are never changed
 * once stored; ADR-003, section 1a). Every other reply goes through {@link RespEncoder}.
 */
public final class ReplyCodec {
    private static final byte[] CRLF = {'\r', '\n'};

    private ReplyCodec() {
    }

    /** The payload length used for output credit (ADR-002, section 4): the bytes the reply carries. */
    public static long payloadLength(Result result) {
        return switch (result) {
            case Result.Status s -> s.text().length();
            case Result.Err e -> e.text().length();
            case Result.Bulk b -> b.value().length;
            case Result.Int i -> Long.toString(i.value()).length();
            case Result.Nil n -> 0;
        };
    }

    /** The reply as a RESP value; a bulk reply is copied, so this is for small replies and tests. */
    public static RespValue toResp(Result result) {
        return switch (result) {
            case Result.Status s -> SimpleString.ofAscii(s.text());
            case Result.Err e -> ErrorText.error(e.text());
            case Result.Bulk b -> io.github.garima24112000.strata.protocol.BulkString.of(b.value());
            case Result.Int i -> new IntegerValue(i.value());
            case Result.Nil n -> NullBulkString.INSTANCE;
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

    /** Exact encoded size. */
    static long encodedLength(Result result) {
        if (result instanceof Result.Bulk b) {
            return bulkHeader(b.value().length).length + (long) b.value().length + 2;
        }
        return RespEncoder.encodedLength(toResp(result));
    }

    /**
     * Writes the whole reply into {@code out}, which must have {@link #encodedLength} bytes of room.
     */
    static void encode(Result result, ByteBuffer out) {
        if (result instanceof Result.Bulk b) {
            out.put(bulkHeader(b.value().length));
            out.put(b.value());
            out.put(CRLF);
        } else {
            RespEncoder.encode(toResp(result), out);
        }
    }

    /** The reply as a new array (tests and the manual server). */
    public static byte[] encode(Result result) {
        ByteBuffer out = ByteBuffer.allocate(Math.toIntExact(encodedLength(result)));
        encode(result, out);
        return out.array();
    }
}
