package io.github.garima24112000.strata.protocol;

/**
 * Parser limits for hostile input (ADR-008, section 8).
 *
 * @param maxBulkLength largest declared bulk string length
 * @param maxArrayCount largest declared array count
 * @param maxValueBytes most bytes one top-level item may take on the wire, from its first byte to its
 *     final LF
 * @param maxDepth deepest array nesting in replies (requests are always depth 1)
 * @param maxLineLength most content bytes in a simple string, error or inline line; the ending CR
 *     and LF do not count
 */
public record RespLimits(int maxBulkLength, int maxArrayCount, long maxValueBytes, int maxDepth, int maxLineLength) {

    /** The largest Java array most JVMs will allocate. */
    static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    public RespLimits {
        if (maxBulkLength < 0 || maxBulkLength > MAX_ARRAY_SIZE) {
            throw new IllegalArgumentException("maxBulkLength out of range: " + maxBulkLength);
        }
        if (maxArrayCount < 0 || maxArrayCount > MAX_ARRAY_SIZE) {
            throw new IllegalArgumentException("maxArrayCount out of range: " + maxArrayCount);
        }
        if (maxValueBytes < 1) {
            throw new IllegalArgumentException("maxValueBytes must be positive: " + maxValueBytes);
        }
        if (maxDepth < 1) {
            throw new IllegalArgumentException("maxDepth must be positive: " + maxDepth);
        }
        if (maxLineLength < 0 || maxLineLength > MAX_ARRAY_SIZE) {
            throw new IllegalArgumentException("maxLineLength out of range: " + maxLineLength);
        }
    }

    /** 64 MiB bulk, 2^20 elements, 128 MiB per value, depth 32, 64 KiB lines. */
    public static RespLimits defaults() {
        return new RespLimits(64 << 20, 1 << 20, 128L << 20, 32, 64 << 10);
    }
}
