package io.github.garima24112000.strata.faults;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What a power failure may leave: one test or more for each row of the table in ADR-005, section 1. */
class PowerLossDiskTest {
    private static final int SECTOR = PowerLossDisk.SECTOR;

    private final PowerLossDisk disk = new PowerLossDisk();
    private final Random random = new Random();

    private static byte[] filled(char with, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) with);
        return bytes;
    }

    private static void write(StorageFile file, long position, char with, int length) {
        try {
            assertEquals(length, file.write(ByteBuffer.wrap(filled(with, length)), position));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A synced file, in a synced directory, with this many bytes 's'. */
    private StorageFile syncedFile(String name, int length) throws IOException {
        StorageFile file = disk.create(name);
        write(file, 0, 's', length);
        file.force(true);
        disk.sync();
        return file;
    }

    /** Runs of equal bytes, "s512 a100"; zeros are '0'. */
    private static String text(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (int from = 0, to = 0; from < bytes.length; from = to) {
            while (to < bytes.length && bytes[to] == bytes[from]) {
                to++;
            }
            text.append(text.isEmpty() ? "" : " ").append(bytes[from] == 0 ? '0' : (char) bytes[from]).append(to - from);
        }
        return text.toString();
    }

    private static String text(DiskState state) {
        return state.files().entrySet().stream().map(file -> file.getKey() + "=" + text(file.getValue()))
                .collect(Collectors.joining(", "));
    }

    private static Set<String> all(PowerCut cut) {
        Set<String> states = new TreeSet<>();
        cut.all(state -> {
            assertFalse(state.harmsSynced());
            states.add(text(state));
        });
        return states;
    }

    private Set<String> allNow() {
        return all(disk.cutAt(disk.calls()));
    }

    // ---- the places for a power failure

    /** What is left out differs from the next place only in what a client had been told: the states are the same. */
    @Test
    void onlyPlacesThatSayNothingNewAreLeftOut() throws IOException {
        StorageFile file = syncedFile("f", 512);
        disk.note("a");
        write(file, 512, 'a', 600);
        disk.note("b");
        disk.note("c");
        file.force(false);
        disk.note("d");
        List<Integer> places = new ArrayList<>();
        disk.forEachDifferentCut(cut -> places.add(cut.calls()));
        assertEquals(disk.calls(), places.getLast());
        assertEquals(List.of("a", "b", "c"), disk.cutAt(places.get(places.size() - 2)).notes(), "just before the sync ended");
        int next = 0;
        for (int place = 0; place <= disk.calls(); place++) {
            next += places.get(next) < place ? 1 : 0;
            assertEquals(all(disk.cutAt(place)), all(disk.cutAt(places.get(next))), "place " + place);
            List<Object> notes = disk.cutAt(place).notes();
            assertEquals(notes, disk.cutAt(places.get(next)).notes().subList(0, notes.size()));
        }
        assertTrue(places.size() < disk.calls());
    }

    /** A state is used for several starts, so none of them may change it. */
    @Test
    void aStartOnAStateDoesNotChangeTheState() throws IOException {
        syncedFile("f", 1000);
        DiskState state = disk.cutAt(disk.calls()).nothingKept();
        for (int from : new int[] {0, 500, 1000}) {
            PowerLossDisk next = state.disk();
            try (StorageFile file = next.open("f")) {
                write(file, from, 'n', 100);
                write(file, from, 'm', 50);
            }
            assertEquals("f=s1000", text(state));
            assertEquals("f=s1000", text(next.cutAt(0).nothingKept()));
            assertEquals('m', next.bytes("f")[from]);
        }
    }

    // ---- data

    @Test
    void whatWasWrittenBeforeASyncIsAlwaysThere() throws IOException {
        StorageFile file = syncedFile("f", 700);
        write(file, 700, 'a', 2000);
        file.force(false);
        assertEquals(Set.of("f=s700 a2000"), allNow());
    }

    @Test
    void beforeTheSyncHasEndedNothingIsSure() throws IOException {
        StorageFile file = syncedFile("f", 512);
        write(file, 512, 'a', 512);
        file.force(false);
        assertEquals(Set.of("f=s512 a512"), all(disk.cutAt(disk.calls())));
        assertEquals(Set.of("f=s512", "f=s512 0512", "f=s512 a512"), all(disk.cutAt(disk.calls() - 1)));
    }

    @Test
    void whatIsWrittenDuringASyncIsNotCovered() throws IOException {
        StorageFile file = syncedFile("f", 512);
        write(file, 512, 'a', 512);
        disk.syncsTake(() -> {
            write(file, 1024, 'b', 512);
            return 0;
        });
        file.force(false);
        assertEquals(Set.of("f=s512 a512", "f=s512 a512 0512", "f=s512 a512 b512"), allNow());
    }

    @Test
    void eachSectorIsKeptOrLostOnItsOwn() throws IOException {
        StorageFile file = syncedFile("f", 3 * SECTOR);
        write(file, 0, 'a', 3 * SECTOR); // over synced data, so the size is not in question
        assertEquals(Set.of("f=s1536", "f=a512 s1024", "f=s512 a512 s512", "f=s1024 a512", "f=a1024 s512", "f=a512 s512 a512",
                "f=s512 a1024", "f=a1536"), allNow());
    }

    @Test
    void aSectorIsAsItWasAfterAnyOfItsWrites() throws IOException {
        StorageFile file = syncedFile("f", SECTOR);
        write(file, 0, 'a', 100);
        write(file, 50, 'b', 100);
        assertEquals(Set.of("f=s512", "f=a100 s412", "f=a50 b100 s362"), allNow());
    }

    @Test
    void theSizeDoesNotDependOnTheData() throws IOException {
        StorageFile file = syncedFile("f", 100);
        write(file, 100, 'a', 1000);
        // Sizes 100, 512, 1024 and 1100; three sectors, the first one partly synced.
        assertEquals(Set.of("f=s100", "f=s100 0412", "f=s100 a412", "f=s100 0924", "f=s100 a412 0512", "f=s100 0412 a512", "f=s100 a924",
                "f=s100 01000", "f=s100 a412 0588", "f=s100 0412 a512 076", "f=s100 a924 076", "f=s100 0924 a76",
                "f=s100 a412 0512 a76", "f=s100 0412 a588", "f=s100 a1000"), allNow());
    }

    @Test
    void aWriteCanBeTornAtAnyByte() throws IOException {
        StorageFile file = syncedFile("f", 100);
        write(file, 100, 'a', 40);
        Set<Integer> sizes = new TreeSet<>();
        for (int i = 0; i < 3000; i++) {
            for (DiskState state : disk.cutAt(disk.calls()).usual(random)) {
                if (state.what().contains("a tear")) {
                    byte[] bytes = state.files().get("f");
                    assertEquals(bytes.length == 100 ? "f=s100" : "f=s100 a" + (bytes.length - 100), text(state));
                    sizes.add(bytes.length);
                }
            }
        }
        assertEquals(40, sizes.size(), sizes::toString);
    }

    @Test
    void whatAFailedSyncLostStaysUnsyncedForGood() throws IOException {
        StorageFile file = syncedFile("f", 512);
        write(file, 512, 'a', 512);
        disk.failSyncs(1);
        assertThrows(IOException.class, () -> file.force(false));
        write(file, 1024, 'b', 512);
        file.force(false);
        assertEquals(Set.of("f=s512 0512 b512", "f=s512 a512 b512"), allNow());
        // It can still be read, also by the next process.
        assertEquals("s512 a512 b512", text(disk.afterProcessCrash().bytes("f")));
        // Written once more and synced, it is there.
        write(file, 512, 'c', 512);
        file.force(false);
        assertEquals(Set.of("f=s512 c512 b512"), allNow());
    }

    // ---- names

    @Test
    void aSyncOfANewFileDoesNotSaveItsName() throws IOException {
        StorageFile file = disk.create("f");
        write(file, 0, 'a', 10);
        file.force(true);
        assertEquals(Set.of("", "f=a10"), allNow());
        disk.sync();
        assertEquals(Set.of("f=a10"), allNow());
    }

    @Test
    void aRenameIsOldOrNewAndNeverNeither() throws IOException {
        syncedFile("f", 10);
        StorageFile copy = disk.create("f.tmp");
        write(copy, 0, 'a', 10);
        copy.force(true);
        disk.sync();
        disk.rename("f.tmp", "f");
        assertEquals(Set.of("f=s10, f.tmp=a10", "f=a10"), allNow());
        disk.sync();
        assertEquals(Set.of("f=a10"), allNow());
    }

    @Test
    void aDeletedFileCanComeBack() throws IOException {
        syncedFile("f", 10);
        disk.delete("f");
        assertEquals(List.of(), disk.list());
        assertEquals(Set.of("", "f=s10"), allNow());
        disk.sync();
        assertEquals(Set.of(""), allNow());
    }

    @Test
    void changesOfNamesAreKeptInAnyCombination() throws IOException {
        syncedFile("f", 10);
        disk.delete("f");
        disk.create("g");
        disk.create("h");
        assertEquals(Set.of("", "f=s10", "g=", "h=", "f=s10, g=", "f=s10, h=", "g=, h=", "f=s10, g=, h="), allNow());
    }

    /** A later sync succeeds and says nothing about them (ADR-011, section 9). */
    @Test
    void changesOfNamesThatAFailedSyncLostStayLooseForGood() throws IOException {
        syncedFile("old", 10);
        disk.create("new");
        disk.delete("old");
        disk.failDirectorySyncs(1);
        assertThrows(IOException.class, disk::sync);
        disk.create("later");
        disk.sync();
        assertEquals(Set.of("later=", "later=, new=", "later=, old=s10", "later=, new=, old=s10"), allNow());
        assertEquals(List.of("later", "new"), disk.list(), "the system shows them");
    }

    @Test
    void aNewerSyncedChangeOfANameEndsTheDoubt() throws IOException {
        syncedFile("f", 10);
        for (char with = 'a'; with <= 'b'; with++) {
            StorageFile copy = disk.create("f.tmp");
            write(copy, 0, with, 10);
            copy.force(true);
            disk.rename("f.tmp", "f");
            if (with == 'a') {
                disk.failDirectorySyncs(1);
                assertThrows(IOException.class, disk::sync);
                disk.sync();
                assertEquals(Set.of("f=s10", "f=s10, f.tmp=a10", "f=a10"), allNow(), "still the old file or the new one");
            }
        }
        disk.sync();
        assertEquals(Set.of("f=b10"), allNow());
    }

    @Test
    void aChangeOfANameDuringTheSyncOfTheDirectoryIsNotCovered() throws IOException {
        disk.create("f");
        disk.syncsTake(() -> {
            try {
                disk.create("g");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return 0;
        });
        disk.sync();
        assertEquals(Set.of("f=", "f=, g="), allNow());
    }

    // ---- torn sectors

    @Test
    void aTornSectorHasGarbageOnlyWhereItWasWritten() throws IOException {
        StorageFile file = syncedFile("f", 100);
        write(file, 100, 'a', 600);
        int torn = 0;
        for (int i = 0; i < 2000; i++) {
            for (DiskState state : disk.cutAt(disk.calls()).usual(random)) {
                byte[] bytes = state.files().get("f");
                assertArrayEquals(filled('s', 100), Arrays.copyOf(bytes, 100), state::what);
                boolean garbage = false;
                for (byte b : bytes) {
                    garbage |= b != 's' && b != 'a' && b != 0;
                }
                assertTrue(!garbage || state.what().contains("torn") && !state.harmsSynced(), state::what);
                torn += garbage ? 1 : 0;
            }
        }
        assertTrue(torn > 300 && torn < 2000, torn + " of 24,000 states had garbage"); // 1 in 10 of the 10,000 random ones
    }

    @Test
    void aSectorWithHarmedSyncedBytesIsMarked() throws IOException {
        StorageFile file = syncedFile("f", 612);
        assertTrue(disk.cutAt(disk.calls()).harmedSector(random).isEmpty(), "nothing is being written");
        write(file, 612, 'a', 1000);
        int harmed = 0;
        for (int i = 0; i < 1000; i++) {
            DiskState state = disk.cutAt(disk.calls()).harmedSector(random).orElseThrow();
            byte[] bytes = state.files().get("f");
            assertTrue(state.harmsSynced());
            assertEquals(1612, bytes.length);
            assertArrayEquals(filled('s', 512), Arrays.copyOf(bytes, 512), "the sector before it");
            assertArrayEquals(filled('a', 588), Arrays.copyOfRange(bytes, 1024, 1612), "the sectors behind it");
            harmed += Arrays.equals(filled('s', 100), Arrays.copyOfRange(bytes, 512, 612)) ? 0 : 1;
        }
        assertTrue(harmed > 950, harmed + " of 1,000 harmed synced bytes");
        // With the synced end between two sectors no write shares one with synced bytes.
        PowerLossDisk aligned = new PowerLossDisk();
        aligned.put("f", filled('s', 1024));
        write(aligned.open("f"), 1024, 'a', 10);
        assertTrue(aligned.cutAt(aligned.calls()).harmedSector(random).isEmpty());
    }

    // ---- old blocks

    /** A file "old" with a sector of each of 'x', 'y' and 'z' is deleted; then "f" grows behind its first 512 bytes. */
    private void deleteThenWrite(boolean syncTheDelete) throws IOException {
        disk.put("old", (new String(filled('x', 512), StandardCharsets.US_ASCII) + new String(filled('y', 512), StandardCharsets.US_ASCII)
                + new String(filled('z', 100), StandardCharsets.US_ASCII)).getBytes(StandardCharsets.US_ASCII));
        StorageFile file = syncedFile("f", 512);
        disk.delete("old");
        if (syncTheDelete) {
            disk.sync();
        }
        write(file, 512, 'a', 1024);
    }

    @Test
    void aMissingSectorCanShowABlockOfADeletedFile() throws IOException {
        deleteThenWrite(true);
        assertEquals(Set.of("f=s512", "f=s512 0512", "f=s512 a512", "f=s512 01024", "f=s512 a512 0512", "f=s512 0512 a512", "f=s512 a1024",
                "f=s512 y512", "f=s512 y512 z100 0412", "f=s512 a512 z100 0412", "f=s512 y512 a512"), allNow());
    }

    @Test
    void aBlockIsOnlyUsedAgainOnceTheRemovalIsSynced() throws IOException {
        deleteThenWrite(false);
        for (String state : allNow()) {
            assertFalse(state.replaceAll("old=.*", "").matches(".*[xyz].*"), state);
        }
    }

    @Test
    void anOldBlockNeverReplacesSyncedBytes() throws IOException {
        disk.put("old", filled('x', 2000));
        StorageFile file = syncedFile("f", 600);
        disk.delete("old");
        disk.sync();
        write(file, 600, 'a', 1000);
        for (int i = 0; i < 1000; i++) {
            for (DiskState state : disk.cutAt(disk.calls()).usual(random)) {
                byte[] bytes = state.files().get("f");
                assertArrayEquals(filled('s', 600), Arrays.copyOf(bytes, 600), state::what);
                if (state.what().contains("torn")) {
                    continue; // garbage may be any byte
                }
                for (int at = 600; at < Math.min(1024, bytes.length); at++) {
                    assertTrue(bytes[at] != 'x', "an old block in a sector with synced bytes");
                }
            }
        }
    }

    @Test
    void aReplacedFileAndOneLostInAnEarlierPowerFailureLeaveBlocksToo() throws IOException {
        disk.put("f", filled('x', 1024));
        StorageFile copy = disk.create("f.tmp");
        write(copy, 0, 's', 512);
        copy.force(true);
        disk.rename("f.tmp", "f");
        disk.sync();
        write(copy, 512, 'a', 512);
        assertEquals(Set.of("f=s512", "f=s512 0512", "f=s512 a512", "f=s512 x512"), allNow());

        PowerLossDisk next = disk.afterPowerLoss();
        assertEquals("s512", text(next.bytes("f")));
        write(next.open("f"), 512, 'b', 512);
        assertTrue(all(next.cutAt(next.calls())).contains("f=s512 a512"), "the write that was cut, in the block it had been given");
    }

    // ---- the record

    @Test
    void aPowerFailureCanFollowAProcessCrash() throws IOException {
        StorageFile file = syncedFile("f", 512);
        write(file, 512, 'a', 512);
        PowerLossDisk next = disk.afterProcessCrash();
        assertEquals("s512 a512", text(next.bytes("f")));
        next.sync(); // of the directory only
        assertEquals(Set.of("f=s512", "f=s512 0512", "f=s512 a512"), all(next.cutAt(next.calls())));
        next.open("f").force(false);
        assertEquals(Set.of("f=s512 a512"), all(next.cutAt(next.calls())));
        assertEquals("f=s512", text(disk.cutAt(disk.calls()).nothingKept()), "the first disk is as it was");
    }

    @Test
    void eachCutKnowsWhatHadBeenNoted() throws IOException {
        StorageFile file = disk.create("f");
        disk.note("one");
        write(file, 0, 'a', 1);
        disk.note("two");
        List<String> seen = new ArrayList<>();
        disk.forEachCut(cut -> seen.add(cut.calls() + " " + cut.notes()));
        assertEquals(List.of("0 []", "1 []", "2 [one]", "3 [one]", "4 [one, two]"), seen);
    }

    @Test
    void theUsualStatesAreAmongAll() throws IOException {
        StorageFile file = syncedFile("f", 700);
        write(file, 700, 'a', 1000);
        disk.rename("f", "g");
        disk.create("h");
        PowerCut cut = disk.cutAt(disk.calls());
        assertEquals(5, cut.loosePieces()); // sectors 1, 2 and 3, and two names
        List<DiskState> usual = cut.usual(random);
        assertEquals(12, usual.size());
        Set<String> all = all(cut);
        for (DiskState state : usual.subList(0, 6)) {
            assertTrue(all.contains(text(state)), state::what);
        }
        assertEquals(List.of("f=s700", "g=s700 a1000, h=", "g=s700 01000, h="),
                List.of(text(usual.get(0)), text(usual.get(1)), text(usual.get(5))));
        assertEquals(6, usual.subList(0, 6).stream().map(PowerLossDiskTest::text).distinct().count());
        // The next start works on a copy.
        usual.getFirst().disk().open("f").write(ByteBuffer.wrap(filled('b', 5)), 0);
        assertEquals("f=s700", text(usual.getFirst()));
    }
}
