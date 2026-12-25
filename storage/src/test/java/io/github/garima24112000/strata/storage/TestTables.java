package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.faults.PowerLossDisk;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

/** Tables and entries for tests. */
final class TestTables {
    static final long LOG_ID = 0x1122334455667788L;
    static final long FILE_VALUE = 0xA1B2C3D4E5F60718L;
    /** The time of the last record in ADR-011's example. */
    static final long TIME = 1766600000123L;
    static final long NO_EXPIRY = Long.MIN_VALUE;

    private TestTables() {
    }

    static byte[] b(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /** The lines of a stored file, made by a separate program from ADR-011's tables. */
    static List<byte[]> stored(String resource) throws IOException {
        try (InputStream in = TestTables.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().map(HexFormat.of()::parseHex).toList();
        }
    }

    /** {@code SET k v}, {@code RPUSH l a b}, {@code SET x y}, {@code DEL x}: the example of ADR-011, section 3. */
    static List<TableEntry> example() {
        return List.of(new TableEntry.StringValue(1, b("k"), NO_EXPIRY, b("v")),
                new TableEntry.ListHeader(2, b("l"), 2, 0, 2, NO_EXPIRY),
                new TableEntry.ListElement(2, b("l"), 2, 0, b("a")), new TableEntry.ListElement(2, b("l"), 2, 1, b("b")),
                new TableEntry.Deleted(4, b("x")));
    }

    static ListedTable write(Directory disk, TableHeader header, long maxSeq, List<TableEntry> entries, int bufferBytes)
            throws IOException {
        try (TableWriter writer = TableWriter.create(disk, header, 1, maxSeq, TIME, bufferBytes)) {
            for (TableEntry entry : entries) {
                writer.add(entry);
            }
            return writer.finish();
        }
    }

    static ListedTable write(Directory disk, long fileValue, long maxSeq, List<TableEntry> entries) throws IOException {
        return write(disk, new TableHeader(LOG_ID, 1, fileValue), maxSeq, entries, TableWriter.BUFFER_BYTES);
    }

    static List<TableEntry> read(Directory disk, ListedTable listed) throws IOException {
        List<TableEntry> entries = new ArrayList<>();
        TableFooter footer = TableReader.read(disk, LOG_ID, listed, entries::add);
        assertEquals(entries.size(), footer.entries());
        return entries;
    }

    /** A disk that holds only this table. */
    static PowerLossDisk diskWith(ListedTable listed, byte[] bytes) {
        PowerLossDisk disk = new PowerLossDisk();
        disk.put(listed.name(), bytes);
        return disk;
    }

    /** Every field in words. Records compare arrays by identity, so tests compare these. */
    static String describe(TableEntry entry) {
        String start = entry.getClass().getSimpleName() + " " + entry.seq() + " " + hex(entry.key()) + " ";
        return start + switch (entry) {
            case TableEntry.StringValue e -> e.expiry() + " " + hex(e.value());
            case TableEntry.Deleted e -> "";
            case TableEntry.ListHeader e -> e.generation() + " " + e.head() + " " + e.tail() + " " + e.expiry();
            case TableEntry.HashHeader e -> e.generation() + " " + e.fields() + " " + e.expiry();
            case TableEntry.ListElement e -> e.generation() + " " + e.index() + " " + hex(e.element());
            case TableEntry.HashField e -> e.generation() + " " + hex(e.field()) + " " + hex(e.value());
            case TableEntry.RemovedField e -> e.generation() + " " + hex(e.field());
        };
    }

    static List<String> describe(List<TableEntry> entries) {
        return entries.stream().map(TestTables::describe).toList();
    }

    private static String hex(byte[] bytes) {
        return "'" + HexFormat.of().formatHex(bytes) + "'";
    }

    /** Entries of all kinds in a table's order, with seqs from 1 to {@code maxSeq}. */
    static List<TableEntry> random(Random random, int keys, long maxSeq) {
        List<TableEntry> entries = new ArrayList<>();
        for (byte[] key : names(random, keys)) {
            long seq = seq(random, maxSeq);
            long generation = seq(random, maxSeq);
            long expiry = random.nextBoolean() ? NO_EXPIRY : random.nextLong();
            switch (random.nextInt(4)) {
                case 0 -> entries.add(new TableEntry.StringValue(seq, key, expiry, value(random)));
                case 1 -> entries.add(new TableEntry.Deleted(seq, key));
                case 2 -> {
                    long head = random.nextInt(20) - 10;
                    long tail = head + 1 + random.nextInt(10);
                    entries.add(new TableEntry.ListHeader(seq, key, generation, head, tail, expiry));
                    for (long index = head; index < tail; index++) {
                        if (random.nextInt(3) > 0) {
                            entries.add(new TableEntry.ListElement(seq(random, maxSeq), key, generation, index, value(random)));
                        }
                    }
                }
                default -> {
                    entries.add(new TableEntry.HashHeader(seq, key, generation, 1 + random.nextInt(9), expiry));
                    for (byte[] field : names(random, random.nextInt(6))) {
                        long at = seq(random, maxSeq);
                        entries.add(random.nextInt(3) == 0 ? new TableEntry.RemovedField(at, key, generation, field)
                                : new TableEntry.HashField(at, key, generation, field, value(random)));
                    }
                }
            }
        }
        return entries;
    }

    private static long seq(Random random, long maxSeq) {
        return 1 + random.nextInt((int) maxSeq);
    }

    /** Different names in the order of their unsigned bytes; the empty one is allowed. */
    private static List<byte[]> names(Random random, int count) {
        List<byte[]> names = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] name = new byte[random.nextInt(5)];
            random.nextBytes(name);
            if (names.stream().noneMatch(other -> Arrays.equals(other, name))) {
                names.add(name);
            }
        }
        names.sort(Arrays::compareUnsigned);
        return names;
    }

    /** Mostly short, sometimes as large as a block or larger. */
    private static byte[] value(Random random) {
        byte[] value = new byte[random.nextInt(random.nextInt(8) == 0 ? 6000 : 60)];
        random.nextBytes(value);
        return value;
    }
}
