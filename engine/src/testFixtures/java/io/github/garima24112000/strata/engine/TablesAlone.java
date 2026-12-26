package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.engine.PowerLossMachine.Content;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.TableFiles;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * What the manifest and its tables hold, read without the log (ADR-011, section 11, R8). Nothing on the disk is changed.
 *
 * @param unreadable why they cannot be read, or null; then the rest is empty
 * @param checkpoint K; 0 if there is no manifest
 * @param clockFloor what had expired by this time may be missing
 * @param tables how many tables are listed
 * @param inAFlush there is a table that is not listed, or the beginning of a manifest: a flush was interrupted
 * @param leftoverLogs log files that are not needed any more: a deletion was interrupted, or had not begun
 */
public record TablesAlone(String unreadable, long checkpoint, long clockFloor, int tables, boolean inAFlush, int leftoverLogs,
        List<Content> contents) {

    /** Of a copy of a server's directory, or of one that no server uses. */
    public static TablesAlone in(Path directory) throws IOException {
        try (RealDirectory opened = RealDirectory.open(directory, warning -> { })) {
            return read(opened);
        }
    }

    static TablesAlone read(Directory directory) throws IOException {
        List<String> names = directory.list();
        TableLoader loader = new TableLoader();
        TableFiles.Listed listed;
        CommittedStore store = StartState.empty().store();
        try {
            listed = TableFiles.readListed(directory, loader::entry);
            loader.putInto(store);
        } catch (IOException | RuntimeException e) {
            return new TablesAlone(e.getMessage() == null ? e.toString() : e.getMessage(), 0, 0, 0, false, 0, List.of());
        }
        long unlisted = names.stream().filter(name -> name.startsWith("table-")).count() - (listed == null ? 0 : listed.tables().size());
        long checkpoint = listed == null ? 0 : listed.checkpoint();
        // The last file that begins at K + 1 or earlier is the first one that a start needs.
        long begun = names.stream().filter(name -> name.matches("wal-[0-9]+\\.log"))
                .filter(name -> Long.parseLong(name.replaceAll("[^0-9]", "")) <= checkpoint + 1).count();
        return new TablesAlone(null, checkpoint, listed == null ? 0 : listed.clockFloor(), listed == null ? 0 : listed.tables().size(),
                unlisted > 0 || names.contains("MANIFEST.tmp"), (int) Math.max(0, begun - 1), PowerLossMachine.contents(store));
    }
}
