package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.zip.CRC32C;

/**
 * The random number that marks every file of one log and is part of every record's checksum, so that a client cannot store
 * a value that contains a valid record (ADR-004, sections 1 and 8).
 *
 * <p>It is a secret: it must never reach a client, a log line or an error message. {@link #toString} does not show it.
 */
final class LogId {
    private final long value;

    LogId(long value) {
        this.value = value;
    }

    static LogId random() {
        return new LogId(new SecureRandom().nextLong());
    }

    /** For the file header only. */
    long value() {
        return value;
    }

    /** A checksum that has already taken in this id; a record's length and body follow. */
    CRC32C startRecordChecksum() {
        CRC32C checksum = new CRC32C();
        restart(checksum);
        return checksum;
    }

    void restart(CRC32C checksum) {
        checksum.reset();
        checksum.update(ByteBuffer.allocate(Long.BYTES).putLong(0, value));
    }

    boolean sameAs(LogId other) {
        return value == other.value;
    }

    @Override
    public String toString() {
        return "LogId[secret]";
    }
}
