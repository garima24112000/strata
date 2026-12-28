package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * The first {@value TableFormat#HEADER_BYTES} bytes of a table.
 *
 * @param fileValue random, new for every table, and part of every checksum behind the header
 */
record TableHeader(long logId, long number, long fileValue) {
    private static final int MAGIC_BYTES = TableFormat.HEADER_MAGIC.length;
    private static final int CHECKSUM_AT = TableFormat.HEADER_BYTES - TableFormat.CHECKSUM_BYTES;

    static TableHeader forNewTable(long logId, long number) {
        return new TableHeader(logId, number, new SecureRandom().nextLong());
    }

    ByteBuffer encode() {
        ByteBuffer out = ByteBuffer.allocate(TableFormat.HEADER_BYTES);
        out.put(TableFormat.HEADER_MAGIC).putInt(TableFormat.VERSION).putInt(TableFormat.HEADER_BYTES);
        out.putLong(logId).putLong(number).putLong(fileValue).putInt(0);
        out.putInt(TableFormat.checksum(out.array(), 0, CHECKSUM_AT));
        return out.flip();
    }

    /** @param bytes the first {@value TableFormat#HEADER_BYTES} bytes of the file */
    static TableHeader decode(String name, byte[] bytes) throws StartRefusedException {
        if (!Arrays.equals(bytes, 0, MAGIC_BYTES, TableFormat.HEADER_MAGIC, 0, MAGIC_BYTES)) {
            throw new DamagedFileException(name, 0, "it does not begin as a table does");
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        int version = in.getInt(MAGIC_BYTES); // before the checksum: a newer version may change everything behind it
        if (version > TableFormat.VERSION) {
            throw new StartRefusedException(name + " has format version " + version + "; this server knows versions up to "
                    + TableFormat.VERSION + ". Nothing was changed.");
        }
        if (in.getInt(CHECKSUM_AT) != TableFormat.checksum(bytes, 0, CHECKSUM_AT) || version != TableFormat.VERSION) {
            throw new DamagedFileException(name, 0, "the checksum of its header is wrong");
        }
        return new TableHeader(in.getLong(16), in.getLong(24), in.getLong(32));
    }

    /** Never the log id (ADR-004, section 1). */
    @Override
    public String toString() {
        return "TableHeader[number=" + number + "]";
    }
}
