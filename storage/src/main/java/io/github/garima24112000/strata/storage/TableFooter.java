package io.github.garima24112000.strata.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * The last {@value TableFormat#FOOTER_BYTES} bytes of a table. The 16 bytes for a filter are 0 in this version.
 *
 * @param indexAt the offset of the index
 * @param indexBytes the length of the index with its checksum
 * @param minSeq the first seq that the table covers, whether or not an entry has it
 * @param maxSeq the last one
 * @param timeOfMaxSeq the time of the record at {@code maxSeq}
 */
record TableFooter(long indexAt, long indexBytes, int blocks, long entries, long minSeq, long maxSeq, long timeOfMaxSeq) {
    static final int CHECKSUM_AT = 68;
    private static final int MAGIC_AT = CHECKSUM_AT + TableFormat.CHECKSUM_BYTES;

    ByteBuffer encode(TableHeader header) {
        ByteBuffer out = ByteBuffer.allocate(TableFormat.FOOTER_BYTES);
        out.putLong(indexAt).putLong(indexBytes).putLong(0).putLong(0).putInt(blocks).putLong(entries);
        out.putLong(minSeq).putLong(maxSeq).putLong(timeOfMaxSeq);
        out.putInt(checksum(header, indexAt + indexBytes, out.array())).put(TableFormat.FOOTER_MAGIC);
        return out.flip();
    }

    /** @param at the offset of the footer in the file */
    static TableFooter decode(String name, TableHeader header, long at, byte[] bytes) throws StartRefusedException {
        if (!Arrays.equals(bytes, MAGIC_AT, bytes.length, TableFormat.FOOTER_MAGIC, 0, TableFormat.FOOTER_MAGIC.length)) {
            throw new DamagedFileException(name, at, "it does not end as a table does");
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        if (in.getInt(CHECKSUM_AT) != checksum(header, at, bytes)) {
            throw new DamagedFileException(name, at, "the checksum of its footer is wrong");
        }
        TableFooter footer = new TableFooter(in.getLong(0), in.getLong(8), in.getInt(32), in.getLong(36), in.getLong(44),
                in.getLong(52), in.getLong(60));
        boolean noFilter = in.getLong(16) == 0 && in.getLong(24) == 0;
        boolean fits = footer.indexAt >= TableFormat.HEADER_BYTES && footer.indexAt < at
                && footer.indexBytes == at - footer.indexAt && footer.indexBytes > TableFormat.CHECKSUM_BYTES;
        if (!noFilter || !fits || footer.blocks < 1 || footer.entries < footer.blocks || footer.minSeq < 1
                || footer.maxSeq < footer.minSeq) {
            throw new DamagedFileException(name, at, "the checksum of its footer is right, but its fields cannot be");
        }
        return footer;
    }

    private static int checksum(TableHeader header, long at, byte[] footer) {
        CRC32C checksum = new CRC32C();
        TableFormat.restart(checksum, header.logId(), header.fileValue(), at);
        checksum.update(footer, 0, CHECKSUM_AT);
        return (int) checksum.getValue();
    }
}
