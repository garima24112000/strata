package io.github.garima24112000.strata.engine;

/**
 * Absolute expiry times (ADR-009, section 1): epoch milliseconds, or {@link #NONE}. A value with
 * expiry {@code at} is live at time t when t ≤ at (Redis's rule: a key is live in its last
 * millisecond), and expired when t > at.
 */
public final class Expiry {
    /** No expiry. Every stored expiry is above the time it was set at, so this value is never one. */
    public static final long NONE = Long.MIN_VALUE;

    private Expiry() {
    }

    /** Whether a value with expiry {@code at} is live at time {@code t}. */
    public static boolean live(long at, long t) {
        return at == NONE || t <= at;
    }
}
