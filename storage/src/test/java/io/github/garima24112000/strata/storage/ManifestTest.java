package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.FailingDisk;
import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The manifest's bytes and its replacement (ADR-011, sections 4 and 6). */
class ManifestTest {
    private static final ListedTable TABLE = new ListedTable(1, 311, 1, 4, TestTables.FILE_VALUE, 0x82A006B0);
    private static final Manifest EXAMPLE =
            new Manifest(1, TestTables.LOG_ID, 4, TestTables.TIME, 1766600000900L, 2, List.of(TABLE));

    private final Random random = new Random();

    private static byte[] example() throws IOException {
        return TestLog.join(TestTables.stored("/manifest-v1.hex").toArray(byte[][]::new));
    }

    private static PowerLossDisk diskWith(byte[] bytes) {
        PowerLossDisk disk = new PowerLossDisk();
        disk.put(Manifest.NAME, bytes);
        return disk;
    }

    @Test
    void theExampleIsWrittenAndReadByteForByte() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        EXAMPLE.replaceIn(disk);
        assertArrayEquals(example(), disk.bytes("MANIFEST"));
        assertEquals(List.of("MANIFEST"), disk.list());
        assertEquals(EXAMPLE, Manifest.read(diskWith(example())));
    }

    @Test
    void everyChangedByteIsDetected() throws IOException {
        byte[] good = example();
        for (int at = 0; at < good.length; at++) {
            for (int flip = 1; flip < 256; flip++) {
                byte[] changed = good.clone();
                changed[at] ^= (byte) flip;
                assertThrows(StartRefusedException.class, () -> Manifest.read(diskWith(changed)),
                        "byte " + at + " changed by " + flip);
            }
        }
    }

    /** Only a directory without the file has no manifest. A damaged one never counts as none: its log may be gone. */
    @Test
    void aDamagedManifestStopsTheStart() throws IOException {
        assertNull(Manifest.read(new PowerLossDisk()));
        byte[] changed = example();
        changed[39] ^= 1; // the checkpoint
        String message = assertThrows(DamagedFileException.class, () -> Manifest.read(diskWith(changed))).getMessage();
        assertEquals("MANIFEST is damaged at offset 0: its checksum is wrong. Nothing was changed.", message);
        for (int length = 0; length < example().length; length++) {
            byte[] cut = Arrays.copyOf(example(), length);
            assertThrows(DamagedFileException.class, () -> Manifest.read(diskWith(cut)), "cut to " + length);
        }
        assertThrows(DamagedFileException.class, () -> Manifest.read(diskWith(Arrays.copyOf(example(), 121))));
    }

    @Test
    void aNewerVersionIsRefused() throws IOException {
        byte[] newer = Arrays.copyOf(example(), 50); // nothing but the first 12 bytes has to be as in version 1
        newer[11] = 2;
        String message = assertThrows(StartRefusedException.class, () -> Manifest.read(diskWith(newer))).getMessage();
        assertEquals("MANIFEST has format version 2; this server knows versions up to 1. Nothing was changed.", message);
    }

    /** T-2 and the table numbers: such a manifest is not written, and one with a right checksum is not accepted. */
    @Test
    void tablesThatDoNotJoinAreRefused() throws IOException {
        ListedTable next = new ListedTable(2, 200, 5, 9, 7, 7);
        manifest(9, 3, TABLE, next); // is right
        manifest(0, 1);
        assertThrows(IllegalArgumentException.class, () -> manifest(9, 3, next), "seqs 1 to 4 are missing");
        assertThrows(IllegalArgumentException.class, () -> manifest(9, 3, next, TABLE), "not in the order of their seqs");
        assertThrows(IllegalArgumentException.class, () -> manifest(4, 3, TABLE, next), "K before the end");
        assertThrows(IllegalArgumentException.class, () -> manifest(10, 3, TABLE, next), "K past the end");
        assertThrows(IllegalArgumentException.class, () -> manifest(9, 2, TABLE, next), "the next number is taken");
        assertThrows(IllegalArgumentException.class,
                () -> manifest(9, 3, TABLE, new ListedTable(1, 200, 5, 9, 7, 7)), "one number twice");

        byte[] gap = example();
        gap[72 + 16 + 7] = 2; // the table begins at seq 2
        ByteBuffer.wrap(gap).putInt(116, TableFormat.checksum(gap, 0, 116));
        String message = assertThrows(DamagedFileException.class, () -> Manifest.read(diskWith(gap))).getMessage();
        assertTrue(message.contains("after seq 0 it lists a table for seqs 2 to 4"), message);
    }

    private static Manifest manifest(long checkpoint, long nextTable, ListedTable... tables) {
        return new Manifest(1, 1, checkpoint, 0, 0, nextTable, List.of(tables));
    }

    /** A disk that has held this manifest from the start, so that no power failure comes before it. */
    private static PowerLossDisk startingWith(Manifest manifest) {
        return diskWith(manifest.encode().array()).afterPowerLoss();
    }

    /** Several sectors long, so that a power failure can leave a part of it. */
    private Manifest large(long edition) {
        return TableProperties.randomManifest(random, edition, 30);
    }

    /**
     * A power failure at every call, and every state it may leave: the old manifest or the new one, each whole, and the new one
     * once the replacement has returned.
     */
    @Test
    void aPowerFailureLeavesTheOldOrTheNewOne() throws IOException {
        Manifest old = large(7);
        PowerLossDisk disk = startingWith(old);
        Manifest replacement = large(8);
        replacement.replaceIn(disk);
        assertEquals(Set.of(old, replacement), foundAfterPowerFailures(disk, old, replacement));
    }

    @Test
    void aPowerFailureDuringTheFirstOneLeavesNoneOrAllOfIt() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Manifest first = large(1);
        first.replaceIn(disk);
        Set<Manifest> both = new HashSet<>(Arrays.asList(null, first));
        assertEquals(both, foundAfterPowerFailures(disk, null, first));
    }

    /** A start that finds an interrupted replacement deletes the temporary file, unread, and may be interrupted again. */
    @Test
    void aSecondPowerFailureChangesNothing() throws IOException {
        Manifest old = large(7);
        PowerLossDisk disk = startingWith(old);
        large(8).replaceIn(disk);
        PowerCut beforeTheRename = disk.cutAt(disk.calls() - 3);
        DiskState left = beforeTheRename.everythingKept();
        assertTrue(left.files().containsKey(Manifest.TEMPORARY), "the test must stop before the rename: " + left);

        PowerLossDisk again = left.disk();
        again.delete(Manifest.TEMPORARY);
        Manifest replacement = large(8);
        replacement.replaceIn(again);
        assertEquals(Set.of(old, replacement), foundAfterPowerFailures(again, old, replacement));
    }

    private Set<Manifest> foundAfterPowerFailures(PowerLossDisk disk, Manifest old, Manifest replacement) {
        Set<Manifest> found = new HashSet<>();
        disk.forEachCut(cut -> {
            boolean returned = cut.calls() == disk.calls();
            cut.all(state -> found.add(checked(state, returned, old, replacement)));
            for (DiskState state : cut.usual(random)) { // also torn sectors
                found.add(checked(state, returned, old, replacement));
            }
        });
        return found;
    }

    private static Manifest checked(DiskState state, boolean returned, Manifest old, Manifest replacement) {
        Manifest manifest;
        try {
            manifest = Manifest.read(state.disk());
        } catch (IOException e) {
            throw new AssertionError("neither the old nor the new manifest: " + state, e);
        }
        if (!replacement.equals(manifest)) {
            assertEquals(old, manifest, state.toString());
            assertTrue(!returned, "the replacement had returned, and the old manifest is back: " + state);
        }
        return manifest;
    }

    @Test
    void aKillAtEveryCallLeavesTheOldOrTheNewOne() throws IOException {
        Manifest old = large(7);
        Manifest replacement = large(8);
        Set<Manifest> found = new HashSet<>();
        for (FailingDisk.Fault fault : List.of(FailingDisk.Fault.STOP, FailingDisk.Fault.STOP_HALF_WAY)) {
            for (int call = 1; call <= 5; call++) {
                PowerLossDisk disk = startingWith(old);
                FailingDisk stopping = new FailingDisk(disk, call, fault);
                assertThrows(FailingDisk.ProcessStopped.class, () -> replacement.replaceIn(stopping), fault + " at " + call);
                found.add(checked(disk, call <= 4 ? old : replacement));
            }
        }
        assertEquals(Set.of(old, replacement), found);
    }

    private static Manifest checked(Directory disk, Manifest expected) throws IOException {
        Manifest manifest = Manifest.read(disk);
        assertEquals(expected, manifest);
        return manifest;
    }

    /** Create, write, sync, rename, sync of the directory: the first error ends it, and nothing is called after it. */
    @Test
    void anErrorAtEveryCallIsReportedAndNothingFollows() throws IOException {
        Manifest old = large(7);
        Manifest replacement = large(8);
        FailingDisk counting = new FailingDisk(startingWith(old), 0, FailingDisk.Fault.ERROR);
        replacement.replaceIn(counting);
        assertEquals(5, counting.calls());
        for (int call = 1; call <= 5; call++) {
            PowerLossDisk disk = startingWith(old);
            FailingDisk failing = new FailingDisk(disk, call, FailingDisk.Fault.ERROR);
            assertThrows(IOException.class, () -> replacement.replaceIn(failing), "call " + call);
            assertEquals(call, failing.calls());
            checked(disk, call <= 4 ? old : replacement);
        }
        PowerLossDisk disk = startingWith(old);
        replacement.replaceIn(new FailingDisk(disk, 2, FailingDisk.Fault.SHORT_WRITE));
        checked(disk, replacement);
    }
}
