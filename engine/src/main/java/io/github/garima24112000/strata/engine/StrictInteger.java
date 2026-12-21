package io.github.garima24112000.strata.engine;

/**
 * Redis's strict integer rule (ADR-009, section 5), for arguments (times, increments) and, from step
 * 4.2, for stored values: an optional {@code -}, then digits with no leading zero (except {@code 0}
 * itself), no {@code +}, no spaces, not {@code -0}, not empty, within a signed 64-bit range.
 */
public final class StrictInteger {
    /** The longest accepted text: {@code -9223372036854775808}. */
    static final int MAX_LENGTH = 20;

    private StrictInteger() {
    }

    /** Whether {@code bytes} is a strict integer. */
    public static boolean isValid(byte[] bytes) {
        int n = bytes.length;
        if (n == 0 || n > MAX_LENGTH) {
            return false;
        }
        boolean negative = bytes[0] == '-';
        int start = negative ? 1 : 0;
        if (start == n) {
            return false; // "-"
        }
        if (bytes[start] == '0') {
            return n == 1; // "0" only; not "-0", "00", "01"
        }
        // Accumulate negatively, so Long.MIN_VALUE fits.
        long value = 0;
        for (int i = start; i < n; i++) {
            int d = bytes[i] - '0';
            if (d < 0 || d > 9) {
                return false;
            }
            if (value < (Long.MIN_VALUE + d) / 10) {
                return false;
            }
            value = value * 10 - d;
        }
        return negative || value != Long.MIN_VALUE;
    }

    /** The value of a strict integer; {@link #isValid} must be true. */
    public static long parse(byte[] bytes) {
        if (!isValid(bytes)) {
            throw new NumberFormatException("not a strict integer");
        }
        boolean negative = bytes[0] == '-';
        long value = 0;
        for (int i = negative ? 1 : 0; i < bytes.length; i++) {
            value = value * 10 - (bytes[i] - '0');
        }
        return negative ? value : -value;
    }
}
