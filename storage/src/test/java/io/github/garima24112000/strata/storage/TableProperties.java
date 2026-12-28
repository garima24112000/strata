package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.garima24112000.strata.faults.PowerLossDisk;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** Tables and manifests with random content. A new seed on every run. */
class TableProperties {
    private static final int MAX_SEQ = 1000;

    @Property
    void aTableIsReadAsItWasWritten(@ForAll @IntRange(min = 1, max = 15) int keys,
            @ForAll @IntRange(min = 8, max = 9000) int bufferBytes, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            List<TableEntry> entries = TestTables.random(random, keys, MAX_SEQ);
            PowerLossDisk disk = new PowerLossDisk();
            TableHeader header = new TableHeader(TestTables.LOG_ID, 1 + random.nextInt(99), random.nextLong());
            ListedTable listed = TestTables.write(disk, header, MAX_SEQ, entries, bufferBytes);
            assertEquals(TestTables.describe(entries), TestTables.describe(TestTables.read(disk, listed)));
            return null;
        });
    }

    @Property
    void aChangedByteOfATableIsFound(@ForAll @IntRange(min = 1, max = 15) int keys, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            PowerLossDisk disk = new PowerLossDisk();
            ListedTable listed = TestTables.write(disk, random.nextLong(), MAX_SEQ, TestTables.random(random, keys, MAX_SEQ));
            byte[] bytes = disk.bytes(listed.name());
            int at = random.nextInt(bytes.length);
            bytes[at] ^= (byte) (1 + random.nextInt(255));
            assertThrows(StartRefusedException.class, () -> TestTables.read(TestTables.diskWith(listed, bytes), listed),
                    "byte " + at + " of " + bytes.length);
            return null;
        });
    }

    @Property
    void aManifestIsReadAsItWasWritten(@ForAll @IntRange(min = 0, max = 60) int tables, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            Manifest manifest = randomManifest(random, 1 + random.nextInt(1000), tables);
            PowerLossDisk disk = new PowerLossDisk();
            manifest.replaceIn(disk);
            assertEquals(manifest, Manifest.read(disk));

            byte[] bytes = disk.bytes(Manifest.NAME);
            int at = random.nextInt(bytes.length);
            bytes[at] ^= (byte) (1 + random.nextInt(255));
            assertThrows(StartRefusedException.class, () -> Manifest.decode(bytes), "byte " + at + " of " + bytes.length);
            return null;
        });
    }

    /** A manifest that lists tables with random fields and any numbers, as after flushes that finished out of order. */
    static Manifest randomManifest(Random random, long edition, int tables) {
        List<Long> numbers = new ArrayList<>();
        for (long number = 1; number <= tables; number++) {
            numbers.add(number);
        }
        Collections.shuffle(numbers, random);
        List<ListedTable> listed = new ArrayList<>();
        long covered = 0;
        for (long number : numbers) {
            long max = covered + 1 + random.nextInt(1000);
            listed.add(new ListedTable(number, 200 + random.nextInt(1 << 20), covered + 1, max, random.nextLong(), random.nextInt()));
            covered = max;
        }
        return new Manifest(edition, random.nextLong(), covered, random.nextLong(), random.nextLong(), tables + 1L + random.nextInt(3),
                listed);
    }
}
