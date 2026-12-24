package io.github.garima24112000.strata.storage;

/**
 * Sizes that tests make small.
 *
 * @param segmentBytes a new file starts when the next record would make this one larger; one record may be larger alone
 * @param bufferBytes the size of the one buffer for writing, and of the one for reading
 */
public record LogSettings(long segmentBytes, int bufferBytes) {
    public static final LogSettings DEFAULT = new LogSettings(LogFormat.DEFAULT_SEGMENT_BYTES, LogFormat.BUFFER_BYTES);

    private static final int MIN_BUFFER_BYTES = 1024; // more than any fixed part that is read at once

    public LogSettings {
        if (bufferBytes < MIN_BUFFER_BYTES || segmentBytes < LogFormat.HEADER_BYTES) {
            throw new IllegalArgumentException("too small: " + segmentBytes + ", " + bufferBytes);
        }
    }
}
