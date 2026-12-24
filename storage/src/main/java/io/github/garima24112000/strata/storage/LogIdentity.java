package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.zip.CRC32C;

/**
 * What marks one log, chosen at random when its directory is created and kept in the header of each of its files
 * (ADR-004, section 1): the log id, which is part of every record's checksum, and the 128-bit secret, which is the key of
 * every record's tag. Without the secret nobody can make a record that recovery takes for real, so a client cannot
 * store one in a value (section 8).
 *
 * <p>Neither may ever reach a client, a log line or an error message. {@link #toString} shows nothing.
 *
 * @param secret0 the first 8 bytes of the secret as they stand in the header, read little-endian as SipHash does
 * @param secret1 the last 8 bytes, likewise
 */
record LogIdentity(long logId, long secret0, long secret1) {
    static LogIdentity random() {
        SecureRandom random = new SecureRandom();
        return new LogIdentity(random.nextLong(), random.nextLong(), random.nextLong());
    }

    /** Makes {@code checksum} ready for a record: it has taken in the log id; the length and the body follow. */
    void restart(CRC32C checksum) {
        checksum.reset();
        checksum.update(ByteBuffer.allocate(Long.BYTES).putLong(0, logId));
    }

    /**
     * A record's tag.
     *
     * @param tagged the record's first {@link LogFormat#START_BYTES} bytes and its checksum
     */
    long tag(byte[] tagged) {
        return SipHash.hash(secret0, secret1, tagged);
    }

    @Override
    public String toString() {
        return "LogIdentity[secret]";
    }
}
