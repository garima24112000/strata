package io.github.garima24112000.strata.protocol;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A second RESP2 parser, for tests only, written from ADR-008 (sections 4 to 9) and not from
 * {@link RespParser}. It is deliberately simple: recursive descent over the whole input, with no
 * state kept between calls. Properties compare {@link RespParser}, fed in pieces, with it.
 *
 * <p>Every byte is read through {@link #at}, which checks the value-size limit first (precedence
 * rule 1) and throws {@link Incomplete} at the end of the input. Errors are thrown at the first
 * byte that breaks a rule, so the first error in the stream wins, as in ADR-008 section 9.
 * Integers are checked with {@link BigInteger}, not with long arithmetic.
 *
 * <p>It also records the role of every byte it read, so properties can tell where a cut fell.
 */
final class ReferenceParser {

    /** What a byte was, for classifying cut positions. */
    enum Role {
        TYPE,
        NUMBER,
        TEXT,
        PAYLOAD,
        INLINE,
        CR,
        LF,
    }

    /** Values, then an error (kind and offset) or a partial item, or neither; and byte roles. */
    record Result(List<RespValue> values, Kind errorKind, long errorOffset, boolean partial, Role[] roles) {
        TestSupport.Outcome outcome() {
            return new TestSupport.Outcome(values, errorKind, errorOffset, partial);
        }
    }

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /** The input ended inside an item. */
    private static final class Incomplete extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Incomplete() {
            super(null, null, false, false);
        }
    }

    private static final class Bad extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final Kind kind;
        final int offset;

        Bad(Kind kind, int offset) {
            super(kind + " at " + offset, null, false, false);
            this.kind = kind;
            this.offset = offset;
        }
    }

    /** A parsed piece and the offset just after it. {@code value} is null for a skipped request. */
    private record Parsed(RespValue value, int end) {
    }

    private record Number(long value, int end) {
    }

    private final byte[] in;
    private final boolean request;
    private final RespLimits limits;
    private final Role[] roles;
    private int itemStart;

    private ReferenceParser(byte[] in, boolean request, RespLimits limits) {
        this.in = in;
        this.request = request;
        this.limits = limits;
        this.roles = new Role[in.length];
    }

    static Result parseRequests(byte[] input, RespLimits limits) {
        return new ReferenceParser(input, true, limits).run();
    }

    static Result parseReplies(byte[] input, RespLimits limits) {
        return new ReferenceParser(input, false, limits).run();
    }

    static Result parse(byte[] input, boolean request, RespLimits limits) {
        return new ReferenceParser(input, request, limits).run();
    }

    private Result run() {
        List<RespValue> values = new ArrayList<>();
        int p = 0;
        try {
            while (p < in.length) {
                itemStart = p;
                Parsed item = request ? request(p) : value(p, 0);
                if (item.value() != null) {
                    values.add(item.value());
                }
                p = item.end();
            }
            return new Result(values, null, -1, false, roles);
        } catch (Incomplete e) {
            return new Result(values, null, -1, true, roles);
        } catch (Bad e) {
            return new Result(values, e.kind, e.offset, false, roles);
        }
    }

    /** The byte at {@code p}: rule 1 (value size) first, then the end of the input. */
    private byte at(int p, Role role) {
        if (p >= in.length) {
            throw new Incomplete();
        }
        if ((long) p - itemStart >= limits.maxValueBytes()) {
            throw new Bad(Kind.VALUE_TOO_LARGE, p);
        }
        roles[p] = role;
        return in[p];
    }

    private static boolean digit(byte b) {
        return b >= '0' && b <= '9';
    }

    /** CR at {@code p} has been read; the byte after it must be LF. Returns the offset after the LF. */
    private int lf(int p) {
        if (at(p + 1, Role.LF) != '\n') {
            throw new Bad(Kind.BAD_LINE_END, p + 1);
        }
        return p + 2;
    }

    // ---- REPLY grammar: any value

    private Parsed value(int p, int enclosing) {
        byte type = at(p, Role.TYPE);
        switch (type) {
            case '+':
            case '-': {
                Parsed line = line(p + 1);
                byte[] text = ((BulkString) line.value()).toByteArray();
                return new Parsed(type == '+' ? SimpleString.of(text) : ErrorValue.of(text), line.end());
            }
            case ':': {
                Number n = integer(p + 1);
                return new Parsed(new IntegerValue(n.value()), n.end());
            }
            case '$': {
                Number n = length(p + 1, limits.maxBulkLength(), false);
                if (n.value() == -1) {
                    return new Parsed(NullBulkString.INSTANCE, n.end());
                }
                return payload(n.end(), (int) n.value());
            }
            case '*': {
                if (enclosing >= limits.maxDepth()) {
                    throw new Bad(Kind.TOO_DEEP, p);
                }
                Number n = length(p + 1, limits.maxArrayCount(), false);
                if (n.value() == -1) {
                    return new Parsed(NullArray.INSTANCE, n.end());
                }
                List<RespValue> items = new ArrayList<>();
                int q = n.end();
                for (long i = 0; i < n.value(); i++) {
                    Parsed item = value(q, enclosing + 1);
                    items.add(item.value());
                    q = item.end();
                }
                return new Parsed(ArrayValue.of(items), q);
            }
            default:
                throw new Bad(Kind.BAD_TYPE, p);
        }
    }

    /** Simple string or error text from {@code p}; returned as a bulk string holding the bytes. */
    private Parsed line(int p) {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        for (int q = p; ; q++) {
            byte b = at(q, Role.TEXT);
            if (b == '\r') {
                roles[q] = Role.CR;
                return new Parsed(BulkString.of(text.toByteArray()), lf(q));
            }
            if (b == '\n') {
                throw new Bad(Kind.BAD_LINE_END, q);
            }
            if (text.size() >= limits.maxLineLength()) {
                throw new Bad(Kind.LINE_TOO_LONG, q);
            }
            text.write(b);
        }
    }

    /** ":" line: 0, or an optional sign and digits not starting with 0; must fit a signed long. */
    private Number integer(int p) {
        int q = p;
        byte b = at(q, Role.NUMBER);
        boolean signed = b == '+' || b == '-';
        boolean negative = b == '-';
        if (signed) {
            b = at(++q, Role.NUMBER);
        }
        if (b == '\n') {
            throw new Bad(Kind.BAD_LINE_END, q);
        }
        if (!digit(b) || (b == '0' && signed)) {
            throw new Bad(Kind.BAD_NUMBER, q); // empty, junk, -0, +0
        }
        boolean leadingZero = b == '0';
        BigInteger magnitude = BigInteger.valueOf(b - '0');
        while (true) {
            b = at(++q, Role.NUMBER);
            if (b == '\r') {
                break;
            }
            if (b == '\n') {
                throw new Bad(Kind.BAD_LINE_END, q);
            }
            if (!digit(b) || leadingZero) {
                throw new Bad(Kind.BAD_NUMBER, q);
            }
            magnitude = magnitude.multiply(BigInteger.TEN).add(BigInteger.valueOf(b - '0'));
            BigInteger v = negative ? magnitude.negate() : magnitude;
            if (v.compareTo(LONG_MIN) < 0 || v.compareTo(LONG_MAX) > 0) {
                throw new Bad(Kind.BAD_NUMBER, q);
            }
        }
        roles[q] = Role.CR;
        BigInteger v = negative ? magnitude.negate() : magnitude;
        return new Number(v.longValueExact(), lf(q));
    }

    /**
     * "$" or "*" line: -1, 0, or digits without a leading zero, at most {@code limit}. In a request
     * a bulk length may not even start with '-'.
     */
    private Number length(int p, int limit, boolean requestBulk) {
        int q = p;
        byte b = at(q, Role.NUMBER);
        if (b == '-') {
            if (requestBulk) {
                throw new Bad(Kind.BAD_LENGTH, q);
            }
            b = at(++q, Role.NUMBER);
            if (b == '\n') {
                throw new Bad(Kind.BAD_LINE_END, q);
            }
            if (b == '0' || !digit(b)) {
                throw new Bad(Kind.BAD_NUMBER, q); // -0, '-' then CR or junk
            }
            if (b != '1') {
                throw new Bad(Kind.BAD_LENGTH, q); // below -1
            }
            b = at(++q, Role.NUMBER);
            if (b == '\n') {
                throw new Bad(Kind.BAD_LINE_END, q);
            }
            if (digit(b)) {
                throw new Bad(Kind.BAD_LENGTH, q); // -10 and lower
            }
            if (b != '\r') {
                throw new Bad(Kind.BAD_NUMBER, q);
            }
            roles[q] = Role.CR;
            return new Number(-1, lf(q));
        }
        if (b == '\n') {
            throw new Bad(Kind.BAD_LINE_END, q);
        }
        if (!digit(b)) {
            throw new Bad(Kind.BAD_NUMBER, q); // empty, '+', junk
        }
        boolean leadingZero = b == '0';
        long v = b - '0';
        if (v > limit) {
            throw new Bad(Kind.BAD_LENGTH, q);
        }
        while (true) {
            b = at(++q, Role.NUMBER);
            if (b == '\r') {
                break;
            }
            if (b == '\n') {
                throw new Bad(Kind.BAD_LINE_END, q);
            }
            if (!digit(b) || leadingZero) {
                throw new Bad(Kind.BAD_NUMBER, q);
            }
            v = v * 10 + (b - '0'); // v <= limit < 2^31 before this, so no overflow
            if (v > limit) {
                throw new Bad(Kind.BAD_LENGTH, q);
            }
        }
        roles[q] = Role.CR;
        return new Number(v, lf(q));
    }

    /** {@code n} payload bytes from {@code p}, then CR LF. */
    private Parsed payload(int p, int n) {
        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            data[i] = at(p + i, Role.PAYLOAD);
        }
        int q = p + n;
        if (at(q, Role.CR) != '\r') {
            throw new Bad(Kind.BAD_LINE_END, q);
        }
        return new Parsed(BulkString.of(data), lf(q));
    }

    // ---- REQUEST grammar: an array of non-null bulk strings, or an inline line

    private Parsed request(int p) {
        if (at(p, Role.TYPE) != '*') {
            roles[p] = Role.INLINE;
            return inline(p);
        }
        Number n = length(p + 1, limits.maxArrayCount(), false);
        if (n.value() <= 0) {
            return new Parsed(null, n.end()); // *0 and *-1 are skipped
        }
        List<RespValue> words = new ArrayList<>();
        int q = n.end();
        for (long i = 0; i < n.value(); i++) {
            if (at(q, Role.TYPE) != '$') {
                throw new Bad(Kind.BAD_TYPE, q);
            }
            Number len = length(q + 1, limits.maxBulkLength(), true);
            Parsed word = payload(len.end(), (int) len.value());
            words.add(word.value());
            q = word.end();
        }
        return new Parsed(ArrayValue.of(words), q);
    }

    private static final byte[] POST = TestSupport.bytes("POST");
    private static final byte[] HOST = TestSupport.bytes("HOST:");

    /**
     * An inline line from {@code p} to its first LF (a CR only directly before it). Words are split
     * on spaces and tabs. Rules per byte, in precedence order: value size (in {@link #at}); the line
     * limit for content bytes; CR LF; NUL and quotes; the cross-protocol check at the byte that ends
     * the first word.
     */
    private Parsed inline(int p) {
        List<byte[]> words = new ArrayList<>();
        ByteArrayOutputStream word = new ByteArrayOutputStream();
        int content = 0;
        for (int q = p; ; q++) {
            byte b = at(q, Role.INLINE);
            if (b == '\r' || b == '\n') {
                roles[q] = b == '\r' ? Role.CR : Role.LF;
                endWord(words, word, q);
                int end = b == '\r' ? lf(q) : q + 1;
                if (words.isEmpty()) {
                    return new Parsed(null, end);
                }
                List<RespValue> items = new ArrayList<>();
                for (byte[] w : words) {
                    items.add(BulkString.of(w));
                }
                return new Parsed(ArrayValue.of(items), end);
            }
            if (content >= limits.maxLineLength()) {
                throw new Bad(Kind.LINE_TOO_LONG, q);
            }
            content++;
            if (b == 0 || b == '"' || b == '\'') {
                throw new Bad(Kind.INLINE, q);
            }
            if (b == ' ' || b == '\t') {
                endWord(words, word, q);
            } else {
                word.write(b);
            }
        }
    }

    private static void endWord(List<byte[]> words, ByteArrayOutputStream word, int q) {
        if (word.size() == 0) {
            return;
        }
        byte[] w = word.toByteArray();
        word.reset();
        if (words.isEmpty() && (sameIgnoringAsciiCase(w, POST) || sameIgnoringAsciiCase(w, HOST))) {
            throw new Bad(Kind.CROSS_PROTOCOL, q);
        }
        words.add(w);
    }

    private static boolean sameIgnoringAsciiCase(byte[] a, byte[] upper) {
        if (a.length != upper.length) {
            return false;
        }
        byte[] up = Arrays.copyOf(a, a.length);
        for (int i = 0; i < up.length; i++) {
            if (up[i] >= 'a' && up[i] <= 'z') {
                up[i] = (byte) (up[i] - 32);
            }
        }
        return Arrays.equals(up, upper);
    }
}
