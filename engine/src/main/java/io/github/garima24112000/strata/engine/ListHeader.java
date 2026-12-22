package io.github.garima24112000.strata.engine;

/**
 * A list's header (ADR-010, section 1). The list is exactly the indexes in [{@code head},
 * {@code tail}); an element's index never changes.
 *
 * @param generation the seq of the write that created the list
 * @param at its expiry, or {@link Expiry#NONE}
 */
public record ListHeader(long generation, long head, long tail, long at) {
    /** What a header stages: its type, then four 64-bit numbers. */
    public static final int STAGED_BYTES = 1 + 4 * Long.BYTES;

    public ListHeader {
        if (generation <= 0) {
            throw new IllegalArgumentException("a generation is a seq: " + generation);
        }
        if (head >= tail) {
            throw new IllegalArgumentException("a list is never empty: [" + head + ", " + tail + ")"); // L-4
        }
    }

    public long length() {
        return tail - head;
    }
}
