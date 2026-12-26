package io.github.garima24112000.strata.engine;

import java.time.Duration;

/**
 * When the log syncs, warns and stops (ADR-004, sections 6 and 9). Tests use smaller values.
 *
 * @param maxDiskBytes no more writes are accepted instead of letting log files and tables grow beyond this (ADR-011, section 9)
 * @param maxUnsyncedBytes B: acknowledged writes that are not synced never take more than this in the log
 * @param syncAfter a sync starts when the oldest acknowledged write that is not synced is this old
 * @param warnAfter T_warn: the server warns when it is this old, or when the log has waited this long for the disk or for a flush
 * @param warnAgainAfter the time between two warnings while it lasts
 * @param stopAfter T_stop: no write is acknowledged while the oldest one is this old
 * @param watchEvery how often the watching thread looks
 * @param closeWithin how long closing waits for the disk; less than a whole shutdown may take, so that clients can still be told
 */
record LogLimits(LogLevel level, long maxDiskBytes, long maxUnsyncedBytes, Duration syncAfter, Duration warnAfter,
        Duration warnAgainAfter, Duration stopAfter, Duration watchEvery, Duration closeWithin) {

    /** The production values. */
    static LogLimits of(LogLevel level, long maxDiskBytes) {
        return new LogLimits(level, maxDiskBytes, 32L << 20, Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Duration.ofMillis(100), Duration.ofSeconds(8));
    }

    LogLimits withMaxUnsyncedBytes(long v) {
        return new LogLimits(level, maxDiskBytes, v, syncAfter, warnAfter, warnAgainAfter, stopAfter, watchEvery,
                closeWithin);
    }

    LogLimits withCloseWithin(Duration v) {
        return new LogLimits(level, maxDiskBytes, maxUnsyncedBytes, syncAfter, warnAfter, warnAgainAfter, stopAfter, watchEvery, v);
    }
}
