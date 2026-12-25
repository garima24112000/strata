package io.github.garima24112000.strata.storage;

import static io.github.garima24112000.strata.storage.TestTables.FILE_VALUE;
import static io.github.garima24112000.strata.storage.TestTables.LOG_ID;
import static io.github.garima24112000.strata.storage.TestTables.NO_EXPIRY;
import static io.github.garima24112000.strata.storage.TestTables.b;
import static io.github.garima24112000.strata.storage.TestTables.describe;
import static io.github.garima24112000.strata.storage.TestTables.diskWith;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.FailingDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;

/** The bytes of table format version 1 (ADR-011, section 3). */
class TableFormatTest {
    private static final int BLOCK_AT = TableFormat.HEADER_BYTES;
    /** Of the example: 161 bytes of block, 22 of index. */
    private static final int INDEX_AT = 209;
    private static final int FOOTER_AT = 231;

    private final PowerLossDisk disk = new PowerLossDisk();

    private static byte[] example() throws IOException {
        return TestLog.join(TestTables.stored("/table-v1.hex").toArray(byte[][]::new));
    }

    private static StartRefusedException refused(ListedTable listed, byte[] bytes, String what) {
        return assertThrows(StartRefusedException.class, () -> TestTables.read(diskWith(listed, bytes), listed), what);
    }

    private static void assertRefusedFor(String reason, ListedTable listed, byte[] bytes) {
        String message = refused(listed, bytes, reason).getMessage();
        assertTrue(message.contains(reason), message);
    }

    @Test
    void theExampleIsWrittenAndReadByteForByte() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        assertArrayEquals(example(), disk.bytes("table-0000000000000000001.sst"));
        assertEquals(new ListedTable(1, 311, 1, 4, FILE_VALUE, 0x82A006B0), listed);

        List<TableEntry> entries = new ArrayList<>();
        TableFooter footer = TableReader.read(diskWith(listed, example()), LOG_ID, listed, entries::add);
        assertEquals(describe(TestTables.example()), describe(entries));
        assertEquals(new TableFooter(INDEX_AT, 22, 1, 5, 1, 4, TestTables.TIME), footer);
    }

    @Test
    void everyChangedByteIsDetected() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        byte[] good = example();
        for (int at = 0; at < good.length; at++) {
            for (int flip = 1; flip < 256; flip++) {
                byte[] changed = good.clone();
                changed[at] ^= (byte) flip;
                refused(listed, changed, "byte " + at + " changed by " + flip);
            }
        }
        for (int length = 0; length < good.length; length++) {
            refused(listed, Arrays.copyOf(good, length), "cut to " + length);
        }
        refused(listed, Arrays.copyOf(good, good.length + 1), "one byte more");
    }

    /**
     * Each part of a table is put into another one of the same log, which has the same content and so the same layout. Both are written here,
     * not stored: if the checksums change, only the exchange may be what is found.
     */
    @Test
    void aBlockOfAnotherTableIsDamage() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        byte[] good = disk.bytes(listed.name());
        PowerLossDisk otherDisk = new PowerLossDisk();
        ListedTable otherTable = TestTables.write(otherDisk, FILE_VALUE + 1, 4, TestTables.example());
        byte[] other = otherDisk.bytes(otherTable.name());

        assertRefusedFor("the checksum of its block is wrong", listed, with(good, other, BLOCK_AT, INDEX_AT));
        assertRefusedFor("the checksum of its index is wrong", listed, with(good, other, INDEX_AT, FOOTER_AT));
        assertRefusedFor("the checksum of its footer is wrong", listed, with(good, other, FOOTER_AT, other.length));
        assertRefusedFor("not the table that the manifest lists", listed, other);
    }

    @Test
    void aBlockOfAnotherDirectoryIsDamage() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        byte[] good = disk.bytes(listed.name());
        PowerLossDisk otherDisk = new PowerLossDisk();
        TestTables.write(otherDisk, new TableHeader(LOG_ID + 1, 1, FILE_VALUE), 4, TestTables.example(), 100);
        byte[] other = otherDisk.bytes(listed.name());

        assertRefusedFor("the checksum of its block is wrong", listed, with(good, other, BLOCK_AT, INDEX_AT));
        assertRefusedFor("belongs to another log", listed, other);
    }

    private static byte[] with(byte[] bytes, byte[] other, int from, int to) {
        byte[] mixed = bytes.clone();
        System.arraycopy(other, from, mixed, from, to - from);
        return mixed;
    }

    /** Three blocks of the same length; the second and the third are exchanged, or the second stands in both places. */
    @Test
    void aBlockAtAnotherPlaceIsDamage() throws IOException {
        List<TableEntry> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            entries.add(new TableEntry.StringValue(1 + i, b("k" + i), NO_EXPIRY, new byte[5000]));
        }
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 3, entries);
        byte[] good = disk.bytes(listed.name());
        int block = 13 + 2 + 8 + 4 + 5000 + 4;
        int second = BLOCK_AT + block;
        byte[] exchanged = good.clone();
        System.arraycopy(good, second, exchanged, second + block, block);
        assertRefusedFor("offset " + (second + block) + ": the checksum of its block is wrong", listed, exchanged);
        System.arraycopy(good, second + block, exchanged, second, block);
        assertRefusedFor("offset " + second + ": the checksum of its block is wrong", listed, exchanged);
    }

    @Test
    void aNewerVersionIsRefused() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        byte[] newer = Arrays.copyOf(example(), 500); // nothing but the first 12 bytes has to be as in version 1
        newer[11] = 2;
        String message = refused(listed, newer, "version 2").getMessage();
        assertEquals("table-0000000000000000001.sst has format version 2; this server knows versions up to 1. Nothing was changed.",
                message);
    }

    /** Right checksums with content that no server writes: a bug, or a later format without a version of its own. */
    @Test
    void contentThatCannotBeIsRefused() throws IOException {
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        assertRefusedFor("an entry of an unknown kind", listed, withByte(48, 8));
        assertRefusedFor("an entry of an unknown kind", listed, withByte(48, 0));
        assertRefusedFor("seq 5 is outside the table's range 1 to 4", listed, withByte(56, 5));
        assertRefusedFor("a key is not greater than the one before it", listed, withByte(61, 'z'));
        assertRefusedFor("an element without a header in front of it", listed, withByte(121 + 13, 'm'));
        assertRefusedFor("an element that does not belong to the header", listed, withByte(121 + 14 + 7, 3));
        assertRefusedFor("an element that does not belong to the header", listed, withByte(156 + 22 + 7, 2));
        assertRefusedFor("an element is not greater than the one before it", listed, withByte(156 + 22 + 7, 0));
        assertRefusedFor("an entry does not end inside its block", listed, withByte(191 + 12, 2));
        assertRefusedFor("another last entry for block 0", listed, withByte(204, 'w'));
    }

    /** The example with one byte of its block changed, and the block's checksum made right again. */
    private static byte[] withByte(int at, int value) throws IOException {
        byte[] bytes = example();
        bytes[at] = (byte) value;
        CRC32C checksum = new CRC32C();
        checksum.update(ByteBuffer.allocate(24).putLong(LOG_ID).putLong(FILE_VALUE).putLong(BLOCK_AT).flip());
        checksum.update(bytes, BLOCK_AT, INDEX_AT - 4 - BLOCK_AT);
        ByteBuffer.wrap(bytes).putInt(INDEX_AT - 4, (int) checksum.getValue());
        return bytes;
    }

    @Test
    void aTableThatIsNotTheListedOneIsRefused() throws IOException {
        ListedTable good = TestTables.write(disk, FILE_VALUE, 4, TestTables.example());
        int checksum = good.footerChecksum();
        for (ListedTable other : List.of(new ListedTable(1, 310, 1, 4, FILE_VALUE, checksum),
                new ListedTable(1, 311, 2, 4, FILE_VALUE, checksum), new ListedTable(1, 311, 1, 5, FILE_VALUE, checksum),
                new ListedTable(1, 311, 1, 4, FILE_VALUE + 1, checksum),
                new ListedTable(1, 311, 1, 4, FILE_VALUE, checksum + 1), new ListedTable(2, 311, 1, 4, FILE_VALUE, checksum))) {
            refused(other, example(), other.toString());
        }
        String missing = assertThrows(StartRefusedException.class, () -> TestTables.read(new PowerLossDisk(), good)).getMessage();
        assertEquals("table-0000000000000000001.sst is missing, but the manifest lists it. Nothing was changed.", missing);
    }

    @Test
    void aBlockEndsAtFourKibibytesAndALargeEntryIsAlone() throws IOException {
        // Each small entry has 13 + 2 + 8 + 4 + 997 = 1,024 bytes, so four of them are exactly one block.
        List<TableEntry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entries.add(new TableEntry.StringValue(1, b("a" + i), NO_EXPIRY, new byte[997]));
        }
        assertEquals(2, blocksOf(entries));
        assertEquals(1, blocksOf(entries.subList(0, 4)));
        entries.add(new TableEntry.StringValue(1, b("b0"), NO_EXPIRY, new byte[4096 - 27])); // exactly 4 KiB: alone
        assertEquals(3, blocksOf(entries));
        entries.add(new TableEntry.StringValue(1, b("c0"), NO_EXPIRY, new byte[100]));
        entries.add(new TableEntry.StringValue(1, b("d0"), NO_EXPIRY, new byte[4096 - 28])); // one byte less: with c0
        assertEquals(4, blocksOf(entries));
    }

    private static int blocksOf(List<TableEntry> entries) throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        ListedTable listed = TestTables.write(disk, FILE_VALUE, 1, entries);
        assertEquals(describe(entries), describe(TestTables.read(disk, listed)));
        return TableReader.read(disk, LOG_ID, listed, entry -> { }).blocks();
    }

    @Test
    void theWriterRefusesWhatTheReaderWould() throws IOException {
        TableEntry list = new TableEntry.ListHeader(1, b("l"), 1, 0, 2, NO_EXPIRY);
        TableEntry hash = new TableEntry.HashHeader(1, b("h"), 1, 1, NO_EXPIRY);
        TableEntry field = new TableEntry.HashField(1, b("h"), 1, b("f"), b("v"));
        List<List<TableEntry>> wrong = List.of(List.of(new TableEntry.Deleted(5, b("k"))),
                List.of(new TableEntry.Deleted(1, b("k")), new TableEntry.Deleted(2, b("k"))),
                List.of(new TableEntry.Deleted(1, new byte[] {(byte) 0x80}), new TableEntry.Deleted(1, new byte[] {0x7F})),
                List.of(field), List.of(list, new TableEntry.ListElement(1, b("l"), 1, 2, b("v"))),
                List.of(list, new TableEntry.ListElement(1, b("l"), 1, -1, b("v"))),
                List.of(hash, new TableEntry.ListElement(1, b("h"), 1, 0, b("v"))),
                List.of(hash, new TableEntry.RemovedField(1, b("h"), 2, b("f"))),
                List.of(hash, field, new TableEntry.RemovedField(1, b("h"), 1, b("f"))));
        for (List<TableEntry> entries : wrong) {
            assertThrows(IllegalArgumentException.class, () -> TestTables.write(new PowerLossDisk(), 1, 4, entries),
                    describe(entries).toString());
        }
        assertThrows(IllegalStateException.class, () -> TestTables.write(new PowerLossDisk(), 1, 4, List.of()));
    }

    /** Only the name still needs a sync: the manifest may list the table after that one. */
    @Test
    void aFinishedTableSurvivesAPowerFailure() throws IOException {
        ListedTable listed = TestTables.write(disk, new TableHeader(LOG_ID, 1, FILE_VALUE), 4, TestTables.example(), 64);
        disk.sync();
        disk.cutAt(disk.calls()).all(state -> {
            try {
                assertEquals(describe(TestTables.example()), describe(TestTables.read(state.disk(), listed)));
            } catch (IOException e) {
                throw new AssertionError(state.toString(), e);
            }
        });
    }

    @Test
    void aFailedCallEndsTheTableAndAShortWriteDoesNot() throws IOException {
        TableHeader header = new TableHeader(LOG_ID, 1, FILE_VALUE);
        FailingDisk counting = new FailingDisk(new PowerLossDisk(), 0, FailingDisk.Fault.ERROR);
        TestTables.write(counting, header, 4, TestTables.example(), 64);
        assertTrue(counting.calls() > 5, "calls: " + counting.calls());
        for (int call = 1; call <= counting.calls(); call++) {
            FailingDisk failing = new FailingDisk(new PowerLossDisk(), call, FailingDisk.Fault.ERROR);
            assertThrows(IOException.class, () -> TestTables.write(failing, header, 4, TestTables.example(), 64));
            assertEquals(call, failing.calls(), "nothing is tried after the failure");

            PowerLossDisk behind = new PowerLossDisk();
            TestTables.write(new FailingDisk(behind, call, FailingDisk.Fault.SHORT_WRITE), header, 4, TestTables.example(), 64);
            assertArrayEquals(example(), behind.bytes(TableFormat.tableName(1)));
        }
    }

    @Test
    void names() {
        assertTrue(TableFormat.isTableName(TableFormat.tableName(Long.MAX_VALUE)));
        assertFalse(TableFormat.isTableName("table-1.sst"));
        assertFalse(TableFormat.isTableName(TableFormat.tableName(1) + ".tmp"));
    }

    @Test
    void theLogIdIsNotShown() {
        String id = Long.toString(LOG_ID);
        assertFalse(new TableHeader(LOG_ID, 1, 2).toString().contains(id));
        assertFalse(new Manifest(1, LOG_ID, 0, 0, 0, 1, List.of()).toString().contains(id));
    }
}
