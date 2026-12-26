package io.github.garima24112000.strata.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes one table from its first byte to its last (ADR-011, section 3): {@link #add} for each entry, in order, then
 * {@link #finish}. Not for several threads.
 *
 * <p>After any failure the table is unusable; its file stays, unlisted, until the next start deletes it.
 */
final class TableWriter implements Closeable {
    static final int BUFFER_BYTES = 1 << 20;

    /** @param last the last entry of the block; only its place is written to the index */
    private record Block(long at, int bytes, TableEntry last) {
    }

    private final StorageFile file;
    private final TableHeader header;
    private final long minSeq;
    private final long maxSeq;
    private final long timeOfMaxSeq;
    private final TableOutput out;
    private final TableOrder order;
    private final List<Block> blocks = new ArrayList<>();
    private long entries;
    /** Where the open block begins; its last entry is null if no block is open. */
    private long blockAt;
    private TableEntry lastInBlock;
    /** Set by {@link #end}. */
    private ListedTable written;

    private TableWriter(StorageFile file, TableHeader header, long minSeq, long maxSeq, long timeOfMaxSeq, int bufferBytes) {
        this.file = file;
        this.header = header;
        this.minSeq = minSeq;
        this.maxSeq = maxSeq;
        this.timeOfMaxSeq = timeOfMaxSeq;
        this.out = new TableOutput(file, header, bufferBytes);
        this.order = new TableOrder(minSeq, maxSeq);
    }

    /**
     * Creates the table's file, under its final name.
     *
     * @param minSeq the first seq the table covers
     * @param maxSeq the last one
     * @param timeOfMaxSeq the time of the record at {@code maxSeq}
     */
    static TableWriter create(Directory directory, TableHeader header, long minSeq, long maxSeq, long timeOfMaxSeq,
            int bufferBytes) throws IOException {
        if (header.number() < 1 || minSeq < 1 || maxSeq < minSeq) {
            throw new IllegalArgumentException("table " + header.number() + " for seqs " + minSeq + " to " + maxSeq);
        }
        StorageFile file = directory.create(TableFormat.tableName(header.number()));
        TableWriter writer = new TableWriter(file, header, minSeq, maxSeq, timeOfMaxSeq, bufferBytes);
        writer.out.putRaw(header.encode());
        return writer;
    }

    void add(TableEntry entry) throws IOException {
        String wrong = order.next(entry);
        if (wrong != null) {
            throw new IllegalArgumentException(wrong);
        }
        if (lastInBlock != null && entry.bytes() >= TableFormat.BLOCK_BYTES) {
            endBlock();
        }
        if (lastInBlock == null) {
            blockAt = out.position();
            out.startPart();
        }
        entry.write(out);
        lastInBlock = entry;
        entries++;
        if (out.position() - blockAt >= TableFormat.BLOCK_BYTES) {
            endBlock();
        }
    }

    private void endBlock() throws IOException {
        out.endPart();
        blocks.add(new Block(blockAt, Math.toIntExact(out.position() - blockAt), lastInBlock));
        lastInBlock = null;
    }

    /** Writes the rest: the end of step 1 of ADR-011, section 6. */
    void end() throws IOException {
        if (lastInBlock != null) {
            endBlock();
        }
        if (entries == 0) {
            throw new IllegalStateException("a table without entries: every write leaves at least one");
        }
        long indexAt = out.position();
        out.startPart();
        for (Block block : blocks) {
            out.putLong(block.at());
            out.putInt(block.bytes());
            out.putByte(block.last().kind());
            out.putBytes(block.last().key());
            block.last().writePlace(out);
        }
        out.endPart();
        TableFooter footer = new TableFooter(indexAt, out.position() - indexAt, blocks.size(), entries, minSeq, maxSeq, timeOfMaxSeq);
        ByteBuffer encoded = footer.encode(header);
        int footerChecksum = encoded.getInt(TableFooter.CHECKSUM_AT);
        out.putRaw(encoded);
        out.drain();
        written = new ListedTable(header.number(), out.position(), minSeq, maxSeq, header.fileValue(), footerChecksum);
    }

    /**
     * Syncs the file after {@link #end} (step 2). Its name is safe only after a sync of the directory, which is the caller's next step.
     *
     * @return what the manifest says about the table
     */
    ListedTable sync() throws IOException {
        file.force(true);
        return written;
    }

    /** {@link #end} and {@link #sync}. */
    ListedTable finish() throws IOException {
        end();
        return sync();
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
