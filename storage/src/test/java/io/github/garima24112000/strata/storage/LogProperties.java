package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.TestLog.Rec;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32C;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

/** The log against random records, cuts and changes. A new seed on every run. */
class LogProperties {
    /** A log written in batches, some of them synced; returns its records, and in {@code synced} the last synced seq. */
    private static List<Rec> write(ForgetfulDisk disk, List<Integer> sizes, long seed, long[] synced) throws IOException {
        Random random = new Random(seed);
        LogWriter writer = TestLog.start(disk).writer();
        List<Rec> records = new ArrayList<>();
        long time = 0;
        for (int size : sizes) {
            byte[] effects = new byte[size];
            random.nextBytes(effects);
            time += random.nextInt(3);
            Rec record = new Rec(records.size() + 1, time, 1 + random.nextInt(5), effects);
            writer.append(record);
            records.add(record);
            if (random.nextInt(3) == 0) {
                writer.flush();
                if (random.nextBoolean()) {
                    writer.sync();
                }
            }
        }
        writer.flush();
        synced[0] = writer.syncedSeq();
        return records;
    }

    @Property
    void whatIsWrittenIsReadBack(@ForAll @Size(max = 12) List<@IntRange(min = 5, max = 3000) Integer> sizes, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            ForgetfulDisk disk = new ForgetfulDisk();
            List<Rec> records = write(disk, sizes, seed, new long[1]);
            ForgetfulDisk next = disk.afterProcessCrash();
            assertEquals(records, TestLog.start(next).records());
            assertEquals(records, TestLog.start(next.afterPowerLoss()).records(), "after the rewrite");
            return null;
        });
    }

    @Property
    void afterAPowerLossEverySyncedRecordIsThere(@ForAll @Size(max = 12) List<@IntRange(min = 5, max = 3000) Integer> sizes,
            @ForAll long seed) {
        TryTimeLimit.run(() -> {
            ForgetfulDisk disk = new ForgetfulDisk();
            long[] synced = {0};
            List<Rec> records = write(disk, sizes, seed, synced);
            assertEquals(records.subList(0, (int) synced[0]), TestLog.start(disk.afterPowerLoss()).records());
            return null;
        });
    }

    /** Whatever happens to one place of any file: the start refuses, or it finds the records before that place. */
    @Property
    void aDamagedLogNeverGivesAWrongRecord(
            @ForAll @Size(min = 1, max = 12) List<@IntRange(min = 5, max = 1500) Integer> sizes, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(~seed);
            ForgetfulDisk disk = new ForgetfulDisk();
            List<Rec> records = write(disk, sizes, seed, new long[1]);
            List<String> files = TestLog.logFiles(disk);
            String name = files.get(random.nextInt(files.size()));
            byte[] bytes = disk.bytes(name);
            int at = random.nextInt(bytes.length);
            if (random.nextBoolean()) {
                bytes = Arrays.copyOf(bytes, at);
            } else {
                bytes[at] ^= (byte) (1 + random.nextInt(255));
            }
            ForgetfulDisk damaged = disk.afterProcessCrash();
            damaged.put(name, bytes);
            List<Rec> found;
            try {
                found = TestLog.start(damaged).records();
            } catch (StartRefusedException e) {
                return null;
            }
            assertTrue(name.equals(files.getLast()), "damage in " + name + " did not stop the start");
            assertTrue(found.size() < records.size() || bytes.length == LogFormat.HEADER_BYTES, "the damage was not seen");
            assertEquals(records.subList(0, found.size()), found);
            return null;
        });
    }

    @Property
    void checksumArithmeticAgreesWithTheJdk(@ForAll @Size(max = 200) byte[] first, @ForAll @Size(max = 600) byte[] second) {
        int one = crc(first);
        int two = crc(second);
        assertEquals(crc(TestLog.join(first, second)), Crc32cMath.shift(one, second.length) ^ two);
        int appended = one;
        for (byte next : second) {
            appended = Crc32cMath.append(appended, next);
        }
        assertEquals(crc(TestLog.join(first, second)), appended);
    }

    private static int crc(byte[] bytes) {
        CRC32C checksum = new CRC32C();
        checksum.update(bytes);
        return (int) checksum.getValue();
    }
}
