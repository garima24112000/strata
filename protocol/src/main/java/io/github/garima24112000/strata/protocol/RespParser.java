package io.github.garima24112000.strata.protocol;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * Incremental RESP2 parser (ADR-008). One per connection; not thread-safe.
 *
 * <p>An explicit state machine: every input byte is read once, and everything needed later is
 * copied into fields, so input may arrive in pieces of any size and the caller's buffer may be
 * reused as soon as {@link #next} returns. The parser never keeps a reference to that buffer.
 */
public final class RespParser {
    /** First capacity of a bulk payload array; it then doubles as bytes arrive, up to the declared length. */
    static final int INITIAL_PAYLOAD_CAPACITY = 16 * 1024;
    private static final int INITIAL_ARRAY_CAPACITY = 16;
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] POST = {'P', 'O', 'S', 'T'};
    private static final byte[] HOST = {'H', 'O', 'S', 'T', ':'};

    enum Mode {
        REQUEST,
        REPLY,
    }

    enum State {
        START,
        NUM,
        NUM_LF,
        LINE,
        LINE_LF,
        BULK,
        BULK_CR,
        BULK_LF,
        INLINE,
        INLINE_LF,
        FAILED,
    }

    private enum NumKind {
        INT,
        BULK_LEN,
        ARRAY_LEN,
    }

    private static final class Frame {
        final int want;
        final ArrayList<RespValue> items;

        Frame(int want) {
            this.want = want;
            this.items = new ArrayList<>(Math.min(want, INITIAL_ARRAY_CAPACITY));
        }
    }

    /**
     * Test view of the kept state (ADR-008 worked example). Number fields are 0 outside NUM and NUM_LF,
     * payload fields 0 outside the BULK states. Frames are listed bottom first.
     */
    record Snapshot(State state, long offset, long number, int digits, int payloadFilled, int payloadDeclared,
            List<Integer> frameWants, List<Integer> frameSizes) {
    }

    private final Mode mode;
    private final RespLimits limits;
    private final ArrayDeque<Frame> stack = new ArrayDeque<>();
    private final ByteBuilder line = new ByteBuilder();
    private final ByteBuilder word = new ByteBuilder();
    private final ArrayList<byte[]> words = new ArrayList<>();

    private State state = State.START;
    /** Bytes consumed since the parser was created; the offset of the next byte. */
    private long offset;
    /** Offset of the first byte of the current top-level item. */
    private long itemStart;
    private RespProtocolException failure;
    /** Byte examinations: one per byte stepped through the state machine, one per payload byte copied. */
    private long examined;

    // NUM
    private NumKind numKind;
    private boolean signSeen;
    private boolean negative;
    private boolean zeroFirst;
    /** INT: accumulated as a non-positive number so Long.MIN_VALUE fits. Lengths: non-negative. */
    private long acc;
    private int digits;

    // LINE
    private boolean lineIsError;

    // BULK
    private byte[] payload;
    private int declared;
    private int filled;

    // INLINE: content bytes so far (the ending CR and LF do not count)
    private int inlineLength;

    private RespParser(Mode mode, RespLimits limits) {
        this.mode = mode;
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** For a server reading client commands: arrays of bulk strings, or inline lines. */
    public static RespParser forRequests(RespLimits limits) {
        return new RespParser(Mode.REQUEST, limits);
    }

    /** For a client reading replies: any RESP2 value. */
    public static RespParser forReplies(RespLimits limits) {
        return new RespParser(Mode.REPLY, limits);
    }

    /**
     * Reads from {@code in.position()} up to {@code in.limit()}. Returns the next complete value and
     * leaves the position just after its last byte; or consumes every remaining byte, keeps the
     * partial value, and returns null.
     *
     * @throws RespProtocolException on malformed input; the position is left at the bad byte
     * @throws IllegalStateException if an earlier call threw {@code RespProtocolException}
     */
    public RespValue next(ByteBuffer in) throws RespProtocolException {
        if (state == State.FAILED) {
            throw new IllegalStateException("parser already failed: " + failure.getMessage(), failure);
        }
        while (in.hasRemaining()) {
            if (state == State.START && stack.isEmpty()) {
                itemStart = offset;
            }
            if (offset - itemStart >= limits.maxValueBytes()) {
                throw fail(Kind.VALUE_TOO_LARGE, "request too large");
            }
            if (state == State.BULK) {
                copyPayload(in);
                continue;
            }
            RespValue value = step(in.get(in.position()));
            in.position(in.position() + 1);
            offset++;
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** True if bytes of an unfinished top-level item have been consumed; false after a failure. */
    public boolean hasPartialValue() {
        return state != State.FAILED && (state != State.START || !stack.isEmpty());
    }

    /** Bytes consumed so far; after a failure, the offset of the bad byte. */
    public long offset() {
        return offset;
    }

    // ---- test hooks

    /** Bytes of buffer capacity the parser holds for partial data. */
    long retainedCapacity() {
        return (payload == null ? 0 : payload.length) + line.capacity() + word.capacity();
    }

    /**
     * How many times a byte has been examined (ADR-008 invariant 2): every consumed byte once, plus
     * the byte that failed, if a state rule failed it. A parser that re-read kept bytes would count
     * them again.
     */
    long bytesExamined() {
        return examined;
    }

    Snapshot snapshot() {
        boolean inNumber = state == State.NUM || state == State.NUM_LF;
        boolean inBulk = state == State.BULK || state == State.BULK_CR || state == State.BULK_LF;
        long number = !inNumber ? 0 : numKind == NumKind.INT ? (negative ? acc : -acc) : (negative ? -acc : acc);
        List<Integer> wants = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        for (Iterator<Frame> it = stack.descendingIterator(); it.hasNext(); ) {
            Frame f = it.next();
            wants.add(f.want);
            sizes.add(f.items.size());
        }
        return new Snapshot(state, offset, number, inNumber ? digits : 0, inBulk ? filled : 0, inBulk ? declared : 0,
                wants, sizes);
    }

    // ---- the state machine

    private RespValue step(byte b) throws RespProtocolException {
        examined++;
        switch (state) {
            case START:
                return start(b);
            case NUM:
                number(b);
                return null;
            case NUM_LF:
                if (b != '\n') {
                    throw crlf();
                }
                return finishNumber();
            case LINE:
                lineByte(b);
                return null;
            case LINE_LF:
                if (b != '\n') {
                    throw crlf();
                }
                return finishLine();
            case BULK_CR:
                if (b != '\r') {
                    throw crlf();
                }
                state = State.BULK_LF;
                return null;
            case BULK_LF:
                if (b != '\n') {
                    throw crlf();
                }
                return finishBulk();
            case INLINE:
                return inlineByte(b);
            case INLINE_LF:
                if (b != '\n') {
                    throw crlf();
                }
                return finishInline();
            default:
                throw new IllegalStateException("byte step in state " + state);
        }
    }

    private RespValue start(byte b) throws RespProtocolException {
        if (mode == Mode.REQUEST) {
            if (stack.isEmpty()) {
                if (b == '*') {
                    beginNumber(NumKind.ARRAY_LEN);
                    return null;
                }
                state = State.INLINE;
                inlineLength = 0;
                return inlineByte(b);
            }
            if (b != '$') {
                throw fail(Kind.BAD_TYPE, "expected '$', got " + ErrorText.show(b));
            }
            beginNumber(NumKind.BULK_LEN);
            return null;
        }
        switch (b) {
            case '+' -> beginLine(false);
            case '-' -> beginLine(true);
            case ':' -> beginNumber(NumKind.INT);
            case '$' -> beginNumber(NumKind.BULK_LEN);
            case '*' -> {
                if (stack.size() >= limits.maxDepth()) {
                    throw fail(Kind.TOO_DEEP, "nesting too deep");
                }
                beginNumber(NumKind.ARRAY_LEN);
            }
            default -> throw fail(Kind.BAD_TYPE, "invalid type byte " + ErrorText.show(b));
        }
        return null;
    }

    private void beginNumber(NumKind kind) {
        state = State.NUM;
        numKind = kind;
        signSeen = false;
        negative = false;
        zeroFirst = false;
        acc = 0;
        digits = 0;
    }

    private void number(byte b) throws RespProtocolException {
        if (b == '\r') {
            if (digits == 0) {
                throw badNumber();
            }
            state = State.NUM_LF;
            return;
        }
        if (b == '\n') {
            throw crlf();
        }
        boolean isDigit = b >= '0' && b <= '9';
        int d = b - '0';
        if (numKind == NumKind.INT) {
            if (!isDigit) {
                if (digits == 0 && !signSeen && (b == '+' || b == '-')) {
                    signSeen = true;
                    negative = b == '-';
                    return;
                }
                throw badNumber();
            }
            if (digits == 0) {
                if (d == 0 && signSeen) {
                    throw badNumber(); // -0 and +0
                }
                zeroFirst = d == 0;
            } else if (zeroFirst) {
                throw badNumber(); // leading zero
            }
            long limit = negative ? Long.MIN_VALUE : -Long.MAX_VALUE;
            if (acc < limit / 10) {
                throw badNumber();
            }
            acc *= 10;
            if (acc < limit + d) {
                throw badNumber();
            }
            acc -= d;
            digits++;
            return;
        }
        // bulk length or array count: -1, 0, or digits without a leading zero
        if (!isDigit) {
            if (b == '-' && digits == 0 && !signSeen) {
                if (mode == Mode.REQUEST && numKind == NumKind.BULK_LEN) {
                    throw badLength(); // "$-" inside a request
                }
                signSeen = true;
                negative = true;
                return;
            }
            throw badNumber();
        }
        if (negative) {
            if (digits == 0 && d == 1) {
                acc = 1;
                digits = 1;
                return;
            }
            if (digits == 0 && d == 0) {
                throw badNumber(); // -0
            }
            throw badLength(); // below -1
        }
        if (digits == 0) {
            zeroFirst = d == 0;
        } else if (zeroFirst) {
            throw badNumber(); // leading zero
        }
        long grown = acc * 10 + d;
        long limit = numKind == NumKind.BULK_LEN ? limits.maxBulkLength() : limits.maxArrayCount();
        if (grown > limit) {
            throw badLength();
        }
        acc = grown;
        digits++;
    }

    private RespValue finishNumber() {
        switch (numKind) {
            case INT:
                return complete(new IntegerValue(negative ? acc : -acc));
            case BULK_LEN:
                if (negative) {
                    return complete(NullBulkString.INSTANCE);
                }
                declared = (int) acc;
                filled = 0;
                if (declared == 0) {
                    payload = EMPTY;
                    state = State.BULK_CR;
                } else {
                    payload = new byte[Math.min(declared, INITIAL_PAYLOAD_CAPACITY)];
                    state = State.BULK;
                }
                return null;
            case ARRAY_LEN:
            default:
                int count = negative ? -1 : (int) acc;
                if (mode == Mode.REQUEST && count <= 0) {
                    state = State.START; // *0 and *-1 from a client are skipped, as in Redis (compat.sh: proto-empty-and-null-arrays)
                    return null;
                }
                if (count == -1) {
                    return complete(NullArray.INSTANCE);
                }
                if (count == 0) {
                    return complete(ArrayValue.EMPTY);
                }
                stack.push(new Frame(count));
                state = State.START;
                return null;
        }
    }

    private void beginLine(boolean isError) {
        state = State.LINE;
        lineIsError = isError;
    }

    private void lineByte(byte b) throws RespProtocolException {
        if (b == '\r') {
            state = State.LINE_LF;
            return;
        }
        if (b == '\n') {
            throw crlf();
        }
        if (line.length() >= limits.maxLineLength()) {
            throw fail(Kind.LINE_TOO_LONG, "line too long");
        }
        line.append(b);
    }

    private RespValue finishLine() {
        byte[] bytes = line.toArray();
        line.clear();
        return complete(lineIsError ? ErrorValue.owned(bytes) : SimpleString.owned(bytes));
    }

    private void copyPayload(ByteBuffer in) {
        long budget = limits.maxValueBytes() - (offset - itemStart); // > 0, checked by next()
        int n = (int) Math.min(Math.min(declared - filled, in.remaining()), budget);
        if (filled + n > payload.length) {
            long grown = Math.max(2L * payload.length, (long) filled + n);
            payload = Arrays.copyOf(payload, (int) Math.min(declared, grown));
        }
        in.get(payload, filled, n);
        examined += n;
        filled += n;
        offset += n;
        if (filled == declared) {
            state = State.BULK_CR;
        }
    }

    private RespValue finishBulk() {
        byte[] bytes = payload;
        payload = null;
        return complete(BulkString.owned(bytes));
    }

    private RespValue inlineByte(byte b) throws RespProtocolException {
        if (b == '\n') {
            endWord();
            return finishInline();
        }
        if (b == '\r') {
            endWord();
            state = State.INLINE_LF;
            return null;
        }
        if (inlineLength >= limits.maxLineLength()) {
            throw fail(Kind.LINE_TOO_LONG, "too big inline request");
        }
        inlineLength++;
        if (b == 0) {
            throw fail(Kind.INLINE, "NUL byte in inline request");
        }
        if (b == '"' || b == '\'') {
            throw fail(Kind.INLINE, "quotes are not supported in inline requests");
        }
        if (b == ' ' || b == '\t') {
            endWord();
            return null;
        }
        word.append(b);
        return null;
    }

    private void endWord() throws RespProtocolException {
        if (word.length() == 0) {
            return;
        }
        byte[] w = word.toArray();
        word.clear();
        if (words.isEmpty() && (equalsIgnoreAsciiCase(w, POST) || equalsIgnoreAsciiCase(w, HOST))) {
            throw fail(Kind.CROSS_PROTOCOL, "possible cross-protocol attack (POST or Host:)");
        }
        words.add(w);
    }

    private RespValue finishInline() {
        state = State.START;
        inlineLength = 0;
        if (words.isEmpty()) {
            return null; // empty or blank line: skipped
        }
        ArrayList<RespValue> items = new ArrayList<>(words.size());
        for (byte[] w : words) {
            items.add(BulkString.owned(w));
        }
        words.clear();
        return ArrayValue.owned(items);
    }

    /** Hands a finished value up; returns it if it is a whole top-level value, else null. */
    private RespValue complete(RespValue v) {
        RespValue value = v;
        while (true) {
            Frame top = stack.peek();
            if (top == null) {
                state = State.START;
                return value;
            }
            top.items.add(value);
            if (top.items.size() < top.want) {
                state = State.START;
                return null;
            }
            stack.pop();
            value = ArrayValue.owned(top.items);
        }
    }

    private static boolean equalsIgnoreAsciiCase(byte[] actual, byte[] upperCase) {
        if (actual.length != upperCase.length) {
            return false;
        }
        for (int i = 0; i < actual.length; i++) {
            int c = actual[i];
            if (c >= 'a' && c <= 'z') {
                c -= 'a' - 'A';
            }
            if (c != upperCase[i]) {
                return false;
            }
        }
        return true;
    }

    // ---- errors

    private RespProtocolException fail(Kind kind, String reason) {
        failure = new RespProtocolException(kind, offset, reason);
        state = State.FAILED;
        stack.clear();
        words.clear();
        payload = null;
        return failure;
    }

    private RespProtocolException crlf() {
        return fail(Kind.BAD_LINE_END, "expected CRLF");
    }

    private RespProtocolException badNumber() {
        return fail(Kind.BAD_NUMBER, numberReason());
    }

    private RespProtocolException badLength() {
        return fail(Kind.BAD_LENGTH, numberReason());
    }

    private String numberReason() {
        return switch (numKind) {
            case INT -> "invalid integer";
            case BULK_LEN -> "invalid bulk length";
            case ARRAY_LEN -> "invalid multibulk length";
        };
    }
}
