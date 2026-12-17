package io.github.garima24112000.strata.protocol;

/**
 * Malformed input (ADR-008, section 9). The connection cannot continue: the server sends
 * {@link #toReply()} after the replies to earlier commands, then closes.
 */
public final class RespProtocolException extends Exception {
    private static final long serialVersionUID = 1L;

    /** What rule the input broke. */
    public enum Kind {
        BAD_TYPE,
        BAD_NUMBER,
        BAD_LENGTH,
        BAD_LINE_END,
        LINE_TOO_LONG,
        TOO_DEEP,
        VALUE_TOO_LARGE,
        INLINE,
        CROSS_PROTOCOL,
    }

    private final Kind kind;
    private final long offset;
    private final String reason;

    RespProtocolException(Kind kind, long offset, String reason) {
        super(reason + " (" + kind + " at offset " + offset + ")");
        this.kind = kind;
        this.offset = offset;
        this.reason = reason;
    }

    public Kind kind() {
        return kind;
    }

    /** Stream offset of the byte that made the input invalid. */
    public long offset() {
        return offset;
    }

    /** Printable ASCII; client bytes in it went through {@link ErrorText#show}. */
    public String reason() {
        return reason;
    }

    /** {@code ERR Protocol error: <reason>}, Redis's form. */
    public ErrorValue toReply() {
        return ErrorText.error("ERR Protocol error: " + reason);
    }
}
