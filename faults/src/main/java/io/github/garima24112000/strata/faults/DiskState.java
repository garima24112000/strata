package io.github.garima24112000.strata.faults;

import java.util.List;
import java.util.Map;

/**
 * What one power failure left on the disk.
 *
 * @param what the place of the failure and what was kept, for messages
 * @param files the files by name, as the next start finds them
 * @param freed what files that are gone have left in free blocks
 * @param harmsSynced a drive tore a sector and destroyed <em>synced</em> bytes in it. No guarantee covers this; the server must refuse to
 *     start or cut, and never show a wrong record (ADR-005, section 1, "Torn sectors")
 * @param torn the file with a sector of which only a part of the unsynced data is there and the rest is garbage, or null
 * @param oldBlocks whether a file shows a block of one that is gone
 */
public record DiskState(String what, Map<String, byte[]> files, List<byte[]> freed, boolean harmsSynced, String torn, boolean oldBlocks) {
    /** A new disk with these files, for the next start of the server. */
    public PowerLossDisk disk() {
        return new PowerLossDisk(files, freed);
    }

    @Override
    public String toString() {
        return what;
    }
}
