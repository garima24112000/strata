package io.github.garima24112000.strata.engine;

/**
 * When a memtable is frozen (ADR-011, section 1): after the record with which it reaches either limit. Tests use smaller values.
 *
 * @param chargeBytes what its entries are charged ({@link MemtableCharge})
 * @param logBytes what its records take in the log: a key that is overwritten all the time never fills a memtable, and
 *     its log could never be deleted
 */
public record MemtableLimits(long chargeBytes, long logBytes) {
    /** The production values: 64 MiB of charge, 256 MiB of log. */
    public static final MemtableLimits DEFAULT = new MemtableLimits(64L << 20, 256L << 20);

    public MemtableLimits {
        if (chargeBytes < 1 || logBytes < 1) {
            throw new IllegalArgumentException("a memtable's limits must be positive: " + chargeBytes + " and " + logBytes);
        }
    }
}
