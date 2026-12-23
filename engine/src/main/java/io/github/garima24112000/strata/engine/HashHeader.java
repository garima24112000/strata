package io.github.garima24112000.strata.engine;

/**
 * A hash's header (ADR-010, section 1). Its fields are stored beside it, under its generation.
 *
 * @param generation the seq of the write that created the hash
 * @param count the number of its fields
 * @param at its expiry, or {@link Expiry#NONE}
 */
public record HashHeader(long generation, long count, long at) {
    /** What a header stages: its type, then three 64-bit numbers. */
    public static final int STAGED_BYTES = 1 + 3 * Long.BYTES;

    public HashHeader {
        if (generation <= 0) {
            throw new IllegalArgumentException("a generation is a seq: " + generation);
        }
        if (count <= 0) {
            throw new IllegalArgumentException("a hash is never empty: " + count); // L-4
        }
    }
}
