package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * Reads a listed table from front to back and checks every byte of it (ADR-011, sections 3 and 4). A table that is missing or
 * damaged stops the start, because its records may be gone from the log.
 */
final class TableReader {
    /** Gets the entries in their order. All of them count only if {@link TableReader#read} returns normally. */
    interface EntryHandler {
        void entry(TableEntry entry) throws IOException;
    }

    private final ListedTable listed;
    private final String name;
    private final StorageFile file;
    private final CRC32C checksum = new CRC32C();
    private TableHeader header;

    private TableReader(ListedTable listed, StorageFile file) {
        this.listed = listed;
        this.name = listed.name();
        this.file = file;
    }

    /**
     * Gives every entry of the table to {@code handler}.
     *
     * @throws StartRefusedException if the file is missing, damaged, of a newer version, or not the table that was listed
     */
    static TableFooter read(Directory directory, long logId, ListedTable listed, EntryHandler handler) throws IOException {
        if (!directory.list().contains(listed.name())) {
            throw new StartRefusedException(listed.name() + " is missing, but the manifest lists it. Nothing was changed.");
        }
        try (StorageFile file = directory.open(listed.name())) {
            return new TableReader(listed, file).read(logId, handler);
        }
    }

    private TableFooter read(long logId, EntryHandler handler) throws IOException {
        long size = file.size();
        // First, so that a file of a newer version is called that, whatever its size is.
        header = TableHeader.decode(name, bytes(0, (int) Math.min(size, TableFormat.HEADER_BYTES), TableFormat.HEADER_BYTES));
        if (header.logId() != logId) {
            throw new StartRefusedException(name + " belongs to another log than the manifest. Nothing was changed.");
        }
        if (header.number() != listed.number() || header.fileValue() != listed.fileValue()) {
            throw new DamagedFileException(name, 0, "it is not the table that the manifest lists under this name");
        }
        if (size != listed.bytes() || size < TableFormat.HEADER_BYTES + TableFormat.FOOTER_BYTES) {
            throw new DamagedFileException(name, size, "it has " + size + " bytes, and the manifest says " + listed.bytes());
        }
        long footerAt = size - TableFormat.FOOTER_BYTES;
        byte[] end = bytes(footerAt, TableFormat.FOOTER_BYTES, TableFormat.FOOTER_BYTES);
        TableFooter footer = TableFooter.decode(name, header, footerAt, end);
        if (footer.minSeq() != listed.minSeq() || footer.maxSeq() != listed.maxSeq()
                || ByteBuffer.wrap(end).getInt(TableFooter.CHECKSUM_AT) != listed.footerChecksum()) {
            throw new DamagedFileException(name, footerAt, "its footer is not the one that the manifest lists");
        }
        readBlocks(footer, part(footer.indexAt(), footer.indexBytes(), "index"), handler);
        return footer;
    }

    /** Reads {@code length} bytes into an array of {@code size}. */
    private byte[] bytes(long at, int length, int size) throws IOException {
        byte[] bytes = new byte[size];
        SegmentReader.readFully(file, ByteBuffer.wrap(bytes, 0, length), at);
        return bytes;
    }

    /** A block or the index without its checksum, which is right. */
    private ByteBuffer part(long at, long length, String what) throws IOException {
        if (length <= TableFormat.CHECKSUM_BYTES || length > Integer.MAX_VALUE - 8) {
            throw new DamagedFileException(name, at, "no " + what + " has a length of " + length);
        }
        byte[] bytes = bytes(at, (int) length, (int) length);
        int content = bytes.length - TableFormat.CHECKSUM_BYTES;
        TableFormat.restart(checksum, header.logId(), header.fileValue(), at);
        checksum.update(bytes, 0, content);
        if ((int) checksum.getValue() != ByteBuffer.wrap(bytes).getInt(content)) {
            throw new DamagedFileException(name, at, "the checksum of its " + what + " is wrong");
        }
        return ByteBuffer.wrap(bytes, 0, content);
    }

    private void readBlocks(TableFooter footer, ByteBuffer index, EntryHandler handler) throws IOException {
        TableOrder order = new TableOrder(footer.minSeq(), footer.maxSeq());
        long at = TableFormat.HEADER_BYTES;
        long entries = 0;
        for (int i = 0; i < footer.blocks(); i++) {
            if (index.remaining() < Long.BYTES + Integer.BYTES) {
                throw new DamagedFileException(name, footer.indexAt(), "its index ends before block " + i);
            }
            long listedAt = index.getLong();
            int length = index.getInt();
            if (listedAt != at || length > footer.indexAt() - at) {
                throw new DamagedFileException(name, footer.indexAt(), "its index has block " + i + " at a wrong place");
            }
            ByteBuffer block = part(at, length, "block");
            TableEntry last = null;
            while (block.hasRemaining()) {
                last = nextEntry(block, at, order);
                handler.entry(last);
                entries++;
            }
            if (!isPlaceOf(last, index)) {
                throw new DamagedFileException(name, footer.indexAt(), "its index has another last entry for block " + i);
            }
            at += length;
        }
        if (at != footer.indexAt() || index.hasRemaining() || entries != footer.entries()) {
            throw new DamagedFileException(name, footer.indexAt(), "its blocks, its index and its footer do not agree");
        }
    }

    private TableEntry nextEntry(ByteBuffer block, long blockAt, TableOrder order) throws IOException {
        long at = blockAt + block.position();
        TableEntry entry;
        try {
            entry = TableEntry.read(block);
        } catch (BufferUnderflowException e) {
            throw new DamagedFileException(name, at, "the checksum is right, but an entry does not end inside its block");
        }
        if (entry == null) {
            throw new StartRefusedException(name + ", offset " + at + ": an entry of an unknown kind. It is not skipped, because"
                    + " that could lose a write. Nothing was changed.");
        }
        String wrong = order.next(entry);
        if (wrong != null) {
            throw new DamagedFileException(name, at, "the checksum is right, but the entry cannot be here: " + wrong);
        }
        return entry;
    }

    /** Reads the place of a block's last entry from the index and compares it. */
    private static boolean isPlaceOf(TableEntry last, ByteBuffer index) {
        try {
            if (index.get() != last.kind() || !Arrays.equals(TableFormat.readBytes(index), last.key())) {
                return false;
            }
            return switch (last) {
                case TableEntry.OfKey k -> true;
                case TableEntry.ListElement e -> index.getLong() == e.generation() && index.getLong() == e.index();
                case TableEntry.OfField f ->
                        index.getLong() == f.generation() && Arrays.equals(TableFormat.readBytes(index), f.field());
            };
        } catch (BufferUnderflowException e) {
            return false;
        }
    }
}
