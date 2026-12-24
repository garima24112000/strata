package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;

/**
 * Computes the tags of one file's records (ADR-004, section 1). A tag covers the file's value, the record's start (length,
 * type, seq, time, synced, count) and its checksum. Not safe for use by several threads.
 */
final class RecordTag {
    private static final int START_AT = Long.BYTES;
    private static final int CHECKSUM_AT = START_AT + LogFormat.START_BYTES;

    private final LogIdentity log;
    private final byte[] covered = new byte[CHECKSUM_AT + LogFormat.CHECKSUM_BYTES];

    /** @param file the header of the file the records are in */
    RecordTag(SegmentHeader file) {
        this.log = file.log();
        ByteBuffer.wrap(covered).putLong(file.fileValue());
    }

    /** Takes the first {@link LogFormat#START_BYTES} bytes of the next record. */
    void start(byte[] bytes, int at) {
        System.arraycopy(bytes, at, covered, START_AT, LogFormat.START_BYTES);
    }

    /**
     * The tag of the record whose start was given last.
     *
     * @return as {@code putLong} writes it to the file and {@code getLong} reads it from there
     */
    long of(int checksum) {
        ByteBuffer.wrap(covered).putInt(CHECKSUM_AT, checksum);
        return Long.reverseBytes(log.tag(covered));
    }
}
