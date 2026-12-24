package io.github.garima24112000.strata.storage;

/**
 * A place between two records of the log.
 *
 * @param seq the last record before it
 * @param bytes what the records before it take in the log, counted from the start of this process
 */
public record LogPosition(long seq, long bytes) {
}
