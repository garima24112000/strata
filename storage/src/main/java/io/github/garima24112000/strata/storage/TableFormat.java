package io.github.garima24112000.strata.storage;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/** Names, sizes and checksums of table files, format version 1 (ADR-011, section 3). */
final class TableFormat {
    static final int VERSION = 1;
    static final byte[] HEADER_MAGIC = "STRATASS".getBytes(StandardCharsets.US_ASCII);
    static final byte[] FOOTER_MAGIC = "STRATASE".getBytes(StandardCharsets.US_ASCII);
    static final int HEADER_BYTES = 48;
    static final int FOOTER_BYTES = 80;
    static final int CHECKSUM_BYTES = 4;

    /** A block is closed when its entries have this many bytes. An entry of this size or more has a block of its own. */
    static final int BLOCK_BYTES = 4096;

    static final byte STRING = 1;
    static final byte DELETED = 2;
    static final byte LIST_HEADER = 3;
    static final byte HASH_HEADER = 4;
    static final byte LIST_ELEMENT = 5;
    static final byte HASH_FIELD = 6;
    static final byte REMOVED_FIELD = 7;

    private static final Pattern TABLE_NAME = Pattern.compile("table-\\d{19}\\.sst");

    private TableFormat() {
    }

    static String tableName(long number) {
        return String.format(Locale.ROOT, "table-%019d.sst", number);
    }

    static long numberOf(String tableName) {
        return Long.parseLong(tableName.substring(6, 25));
    }

    static boolean isTableName(String name) {
        return TABLE_NAME.matcher(name).matches();
    }

    /**
     * Makes {@code checksum} ready for a block, the index or the footer: the bytes of the part follow. What it takes in first
     * ties the part to its place, so a part of another table, another directory or another offset does not pass.
     */
    static void restart(CRC32C checksum, long logId, long fileValue, long offset) {
        checksum.reset();
        checksum.update(ByteBuffer.allocate(3 * Long.BYTES).putLong(logId).putLong(fileValue).putLong(offset).flip());
    }

    static int checksum(byte[] bytes, int from, int length) {
        CRC32C checksum = new CRC32C();
        checksum.update(bytes, from, length);
        return (int) checksum.getValue();
    }

    /** Reads a 4-byte length and that many bytes; throws {@link BufferUnderflowException} if they are not all there. */
    static byte[] readBytes(ByteBuffer in) {
        int length = in.getInt();
        if (length < 0 || length > in.remaining()) {
            throw new BufferUnderflowException();
        }
        byte[] bytes = new byte[length];
        in.get(bytes);
        return bytes;
    }
}
