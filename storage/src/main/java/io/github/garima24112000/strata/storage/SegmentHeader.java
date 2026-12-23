package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * The first 48 bytes of a log file.
 *
 * @param firstSeq the seq of the first record this file will hold
 * @param timeFloor the highest record time before this file, 0 if none
 */
record SegmentHeader(long firstSeq, long timeFloor, LogId logId) {
    private static final byte[] MAGIC = "STRATAWL".getBytes(StandardCharsets.US_ASCII);
    private static final int CHECKSUM_AT = LogFormat.HEADER_BYTES - LogFormat.CHECKSUM_BYTES;

    ByteBuffer encode() {
        ByteBuffer out = ByteBuffer.allocate(LogFormat.HEADER_BYTES);
        out.put(MAGIC).putInt(LogFormat.VERSION).putInt(LogFormat.HEADER_BYTES);
        out.putLong(firstSeq).putLong(timeFloor).putLong(logId.value());
        out.putInt(0);
        out.putInt(checksum(out.array()));
        return out.flip();
    }

    /**
     * The format version, if the bytes begin as a log file does, otherwise 0. It is read before anything else is
     * checked, because a newer version may change everything after it.
     */
    static int versionOf(byte[] start) {
        boolean ours = start.length >= MAGIC.length + Integer.BYTES
                && Arrays.equals(start, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
        return ours ? ByteBuffer.wrap(start).getInt(MAGIC.length) : 0;
    }

    /** The header in these bytes, or null if they are not a whole, undamaged header of version 1. */
    static SegmentHeader decode(byte[] bytes) {
        if (bytes.length < LogFormat.HEADER_BYTES || versionOf(bytes) != LogFormat.VERSION) {
            return null;
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        if (in.getInt(CHECKSUM_AT) != checksum(bytes)) {
            return null;
        }
        return new SegmentHeader(in.getLong(16), in.getLong(24), new LogId(in.getLong(32)));
    }

    private static int checksum(byte[] header) {
        CRC32C checksum = new CRC32C();
        checksum.update(header, 0, CHECKSUM_AT);
        return (int) checksum.getValue();
    }
}
