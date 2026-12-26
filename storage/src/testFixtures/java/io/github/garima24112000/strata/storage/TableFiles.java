package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.util.List;

/** Looks at the manifest and the tables on a disk, and makes some, for tests of other modules. */
public final class TableFiles {
    /** What a manifest says, without the log id. */
    public record Listed(long edition, long checkpoint, long timeOfCheckpoint, long clockFloor, long nextTable, List<ListedTable> tables) {
    }

    private TableFiles() {
    }

    /** The manifest of the directory, or null if it has none. */
    public static Listed manifest(Directory directory) throws IOException {
        Manifest m = Manifest.read(directory);
        return m == null ? null : new Listed(m.edition(), m.checkpoint(), m.timeOfCheckpoint(), m.clockFloor(), m.nextTable(), m.tables());
    }

    /** Gives every entry of the listed tables to {@code handler}, the newest table first, as a start does. Null if there is no manifest. */
    public static Listed readListed(Directory directory, TableEntryHandler handler) throws IOException {
        Manifest m = Manifest.read(directory);
        if (m == null) {
            return null;
        }
        for (ListedTable table : m.tables().reversed()) {
            TableReader.read(directory, m.logId(), table, handler);
        }
        return manifest(directory);
    }

    /** Puts this manifest in the place of the directory's, for the log with this file. */
    public static void replaceManifest(Directory directory, byte[] logFile, Listed m) throws IOException {
        new Manifest(m.edition(), logIdOf(logFile), m.checkpoint(), m.timeOfCheckpoint(), m.clockFloor(), m.nextTable(), m.tables())
                .replaceIn(directory);
    }

    private static long logIdOf(byte[] logFile) {
        return SegmentHeader.decode(logFile).log().logId();
    }

    public static String name(ListedTable table) {
        return table.name();
    }

    public static String name(long number) {
        return TableFormat.tableName(number);
    }

    /** The names of the directory's tables, listed or not. */
    public static List<String> tables(Directory directory) throws IOException {
        return directory.list().stream().filter(TableFormat::isTableName).toList();
    }

    /** The last seq that a table covers, from its footer; the table need not be listed. */
    public static long maxSeq(Directory directory, String table) throws IOException {
        try (StorageFile file = directory.open(table)) {
            byte[] start = new byte[TableFormat.HEADER_BYTES];
            SegmentReader.readFully(file, java.nio.ByteBuffer.wrap(start), 0);
            byte[] end = new byte[TableFormat.FOOTER_BYTES];
            long at = file.size() - end.length;
            SegmentReader.readFully(file, java.nio.ByteBuffer.wrap(end), at);
            return TableFooter.decode(table, TableHeader.decode(table, start), at, end).maxSeq();
        }
    }

    /** Writes a whole table for the log with this file, synced and with its name. It is not listed. */
    public static ListedTable write(Directory directory, byte[] logFile, long number, long minSeq, long maxSeq, long time,
            List<TableEntry> entries) throws IOException {
        try (TableWriter writer = TableWriter.create(directory, TableHeader.forNewTable(logIdOf(logFile), number), minSeq, maxSeq, time, 4096)) {
            for (TableEntry entry : entries) {
                writer.add(entry);
            }
            ListedTable table = writer.finish();
            directory.sync();
            return table;
        }
    }
}
