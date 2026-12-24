package io.github.garima24112000.strata.engine;

/**
 * What the log knows for {@code INFO} (ADR-004, section 6). The byte counts and ages are about acknowledged writes, so under
 * {@link LogLevel#ALWAYS} they are always 0.
 *
 * @param durableSeq D: every write up to it is synced
 * @param unsyncedBytes U: what the acknowledged writes that are not synced take in the log
 * @param maxUnsyncedBytes the highest U since the start
 * @param oldestUnsyncedMillis how long ago the oldest of them was acknowledged; 0 if there is none
 * @param maxOldestUnsyncedMillis the highest such age since the start
 * @param stalled whether the disk has kept the log waiting for so long that the server warns
 * @param logBytes the size of all log files at the last commit
 * @param logSegments how many files there were then
 */
public record LogInfo(LogLevel level, long durableSeq, long unsyncedBytes, long maxUnsyncedBytes, long oldestUnsyncedMillis,
        long maxOldestUnsyncedMillis, boolean stalled, long logBytes, int logSegments) {
}
