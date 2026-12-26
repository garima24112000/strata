package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Which tables count, and from where the log is still needed (ADR-011, section 4). One small file, replaced as a whole, so it is
 * the old or the new one after any crash.
 *
 * @param edition 1 for the first manifest of a directory, plus 1 for each one after it
 * @param logId of the log and the tables; never shown
 * @param checkpoint K: every write up to this seq is in the tables
 * @param timeOfCheckpoint the time of the record at K
 * @param clockFloor the executor's time may not start below this
 * @param nextTable the number of the next table
 * @param tables in the order of their seqs; their ranges join without a gap, from 1 to K (T-2)
 */
record Manifest(long edition, long logId, long checkpoint, long timeOfCheckpoint, long clockFloor, long nextTable,
        List<ListedTable> tables) {
    static final String NAME = "MANIFEST";
    /** Never read: what it holds may be half of a manifest. */
    static final String TEMPORARY = "MANIFEST.tmp";
    static final int VERSION = 1;
    static final int HEADER_BYTES = 72;
    static final int TABLE_BYTES = 44;

    private static final byte[] MAGIC = "STRATAMF".getBytes(StandardCharsets.US_ASCII);
    private static final int TABLES_AT = 64;
    private static final int EMPTY_BYTES = HEADER_BYTES + TableFormat.CHECKSUM_BYTES;

    Manifest {
        tables = List.copyOf(tables);
        String wrong = whatIsWrong(edition, checkpoint, nextTable, tables);
        if (wrong != null) {
            throw new IllegalArgumentException(wrong);
        }
    }

    private static String whatIsWrong(long edition, long checkpoint, long nextTable, List<ListedTable> tables) {
        long covered = 0;
        Set<Long> numbers = new HashSet<>();
        for (ListedTable table : tables) {
            if (table.minSeq() != covered + 1 || table.maxSeq() < table.minSeq()) {
                return "after seq " + covered + " it lists a table for seqs " + table.minSeq() + " to " + table.maxSeq();
            }
            if (table.number() < 1 || table.number() >= nextTable || !numbers.add(table.number())) {
                return "it lists table " + table.number() + " twice, or the next number " + nextTable + " is not above it";
            }
            covered = table.maxSeq();
        }
        if (covered != checkpoint) {
            return "its tables end at seq " + covered + ", but the checkpoint is " + checkpoint;
        }
        return edition < 1 || nextTable < 1 ? "edition " + edition + ", next table " + nextTable : null;
    }

    ByteBuffer encode() {
        ByteBuffer out = ByteBuffer.allocate(Math.addExact(EMPTY_BYTES, Math.multiplyExact(TABLE_BYTES, tables.size())));
        out.put(MAGIC).putInt(VERSION).putInt(HEADER_BYTES);
        out.putLong(edition).putLong(logId).putLong(checkpoint).putLong(timeOfCheckpoint).putLong(clockFloor);
        out.putLong(nextTable).putInt(tables.size()).putInt(0);
        for (ListedTable table : tables) {
            out.putLong(table.number()).putLong(table.bytes()).putLong(table.minSeq()).putLong(table.maxSeq());
            out.putLong(table.fileValue()).putInt(table.footerChecksum());
        }
        out.putInt(TableFormat.checksum(out.array(), 0, out.position()));
        return out.flip();
    }

    static Manifest decode(byte[] bytes) throws StartRefusedException {
        if (bytes.length < MAGIC.length + Integer.BYTES || !Arrays.equals(bytes, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            throw new DamagedFileException(NAME, 0, "it does not begin as a manifest does");
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        int version = in.getInt(MAGIC.length); // before the checksum: a newer version may change everything behind it
        if (version > VERSION) {
            throw new StartRefusedException(NAME + " has format version " + version + "; this server knows versions up to "
                    + VERSION + ". Nothing was changed.");
        }
        int checksumAt = bytes.length - TableFormat.CHECKSUM_BYTES;
        if (bytes.length < EMPTY_BYTES || in.getInt(checksumAt) != TableFormat.checksum(bytes, 0, checksumAt)
                || version != VERSION) {
            throw new DamagedFileException(NAME, 0, "its checksum is wrong");
        }
        int count = in.getInt(TABLES_AT);
        if (count < 0 || EMPTY_BYTES + (long) TABLE_BYTES * count != bytes.length) {
            throw new DamagedFileException(NAME, TABLES_AT,
                    "its checksum is right, but " + count + " tables do not fit its " + bytes.length + " bytes");
        }
        List<ListedTable> tables = new ArrayList<>();
        in.position(HEADER_BYTES);
        for (int i = 0; i < count; i++) {
            tables.add(new ListedTable(in.getLong(), in.getLong(), in.getLong(), in.getLong(), in.getLong(), in.getInt()));
        }
        long edition = in.getLong(16);
        long checkpoint = in.getLong(32);
        long nextTable = in.getLong(56);
        String wrong = whatIsWrong(edition, checkpoint, nextTable, tables);
        if (wrong != null) {
            throw new DamagedFileException(NAME, 0, "its checksum is right, but " + wrong);
        }
        return new Manifest(edition, in.getLong(24), checkpoint, in.getLong(40), in.getLong(48), nextTable, tables);
    }

    /**
     * Reads the directory's manifest. Nothing is changed.
     *
     * @return null if there is none
     * @throws StartRefusedException if it is damaged or of a newer version. No crash leaves such a file, because it was synced
     *     before it got its name; going on without it would show old data or none
     */
    static Manifest read(Directory directory) throws IOException {
        if (!directory.list().contains(NAME)) {
            return null;
        }
        try (StorageFile file = directory.open(NAME)) {
            long size = file.size();
            if (size > Integer.MAX_VALUE - 8) {
                throw new DamagedFileException(NAME, 0, "no manifest has " + size + " bytes");
            }
            byte[] bytes = new byte[(int) size];
            SegmentReader.readFully(file, ByteBuffer.wrap(bytes), 0);
            return decode(bytes);
        }
    }

    /**
     * Puts this manifest in the place of the directory's old one, if there is one (ADR-011, section 6, steps 4 to 7). When this
     * returns, it survives a power failure. One thread at a time, and {@link #TEMPORARY} must not exist.
     *
     * <p>If it throws, either manifest may be there after a crash, and nothing may be tried again (section 9).
     */
    void replaceIn(Directory directory) throws IOException {
        try (StorageFile file = directory.create(TEMPORARY)) {
            LogWriter.writeFully(file, encode(), 0);
            file.force(true);
        }
        directory.rename(TEMPORARY, NAME);
        directory.sync();
    }

    /** Never the log id (ADR-004, section 1). */
    @Override
    public String toString() {
        return "Manifest[edition=" + edition + ", checkpoint=" + checkpoint + ", tables=" + tables.size() + "]";
    }
}
