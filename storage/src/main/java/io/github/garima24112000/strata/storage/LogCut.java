package io.github.garima24112000.strata.storage;

/**
 * An interrupted write that was cut from the end of the log.
 *
 * @param offset where the cut began in the file
 * @param seq the first seq that is not in the log any more; the next write gets it
 * @param bytes how many bytes were cut
 */
public record LogCut(String file, long offset, long seq, long bytes, String reason) {
}
