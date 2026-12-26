package io.github.garima24112000.strata.engine;

/**
 * When a memtable is frozen (ADR-011, section 1): after the record with which it reaches either limit; and how many threads write
 * them into tables. Tests use other values.
 *
 * @param chargeBytes what its entries are charged ({@link MemtableCharge})
 * @param logBytes what its records take in the log: a key that is overwritten all the time never fills a memtable, and
 *     its log could never be deleted
 * @param flushThreads nothing depends on the number but the speed
 * @param maxFrozen how many frozen memtables may wait to be installed; with a full one behind them the log writes nothing more
 */
public record MemtableLimits(long chargeBytes, long logBytes, int flushThreads, int maxFrozen) {
    private static final int FLUSH_THREADS = 2;
    private static final int MAX_FROZEN = 2;

    /** The production values: 64 MiB of charge, 256 MiB of log, 2 threads, 2 waiting. */
    public static final MemtableLimits DEFAULT = new MemtableLimits(64L << 20, 256L << 20);

    public MemtableLimits {
        if (chargeBytes < 1 || logBytes < 1 || flushThreads < 1 || maxFrozen < 1) {
            throw new IllegalArgumentException("a memtable's limits must be positive: " + chargeBytes + ", " + logBytes + ", " + flushThreads + ", " + maxFrozen);
        }
    }

    public MemtableLimits(long chargeBytes, long logBytes) {
        this(chargeBytes, logBytes, FLUSH_THREADS, MAX_FROZEN);
    }
}
