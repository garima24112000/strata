package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

/** The log against random records, cuts and changes. A new seed on every run. */
class LogProperties {
    /** A log written in batches, some of them synced; returns its records, and in {@code synced} the last synced seq. */
    private static List<Rec> write(PowerLossDisk disk, List<Integer> sizes, long seed, long[] synced) throws IOException {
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
        synced[0] = writer.synced().seq();
        return records;
    }

    @Property
    void whatIsWrittenIsReadBack(@ForAll @Size(max = 12) List<@IntRange(min = 5, max = 3000) Integer> sizes, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            PowerLossDisk disk = new PowerLossDisk();
            List<Rec> records = write(disk, sizes, seed, new long[1]);
            PowerLossDisk next = disk.afterProcessCrash();
            assertEquals(records, TestLog.start(next).records());
            assertEquals(records, TestLog.start(next.afterPowerLoss()).records(), "after the rewrite");
            return null;
        });
    }

    @Property
    void afterAPowerLossEverySyncedRecordIsThere(@ForAll @Size(max = 12) List<@IntRange(min = 5, max = 3000) Integer> sizes,
            @ForAll long seed) {
        TryTimeLimit.run(() -> {
            PowerLossDisk disk = new PowerLossDisk();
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
            PowerLossDisk disk = new PowerLossDisk();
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
            PowerLossDisk damaged = disk.afterProcessCrash();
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

    /**
     * Random bytes in a value whose checksum and tag happen to be right, but which break a rule: they prove nothing, so the
     * search goes on and the interrupted write is cut. Only a record read in sequence may stop the start.
     */
    @Property
    void randomBytesThatMatchByChanceAreNoLaterRecord(@ForAll @IntRange(min = 1, max = 20) int matches, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            LogSettings oneFile = new LogSettings(1L << 30, 1024);
            PowerLossDisk disk = new PowerLossDisk();
            TestLog.start(disk, oneFile).append(20, 2);
            String file = TestLog.lastFile(disk);
            SegmentHeader header = TestLog.headerOf(disk.bytes(file));
            List<byte[]> value = new ArrayList<>(List.of(new byte[60]));
            for (int i = 0; i < matches; i++) {
                byte[] effects = new byte[5 + random.nextInt(100)];
                random.nextBytes(effects);
                // Now and then a field that is right, so that the later rules are reached as well.
                value.add(TestLog.raw(header, random.nextBoolean() ? 1 : random.nextInt(), random.nextBoolean() ? 4 : random.nextLong(),
                        random.nextLong(), random.nextBoolean() ? 2 : -Math.abs(random.nextLong()), random.nextInt(), effects));
            }
            byte[] torn = TestLog.raw(header, 1, 3, 1003, 2, 1, TestLog.join(value.toArray(byte[][]::new)));
            PowerLossDisk crashed = new PowerLossDisk();
            crashed.put(file, TestLog.join(disk.bytes(file), Arrays.copyOf(torn, torn.length - 1)));
            TestLog.Started started = TestLog.start(crashed, oneFile);
            assertEquals(TestLog.records(20, 2), started.records());
            assertEquals(torn.length - 1, started.log().cut().bytes());
            return null;
        });
    }

    /**
     * Several starts, each ended by the death of the process or by a power failure at any call, after which the run goes on from
     * one of the states that may be left.
     */
    @Property(tries = 5000)
    void everyPowerFailureLeavesWhatWasSynced(@ForAll @IntRange(min = 1, max = 5) int starts, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            LogSettings settings = random.nextBoolean() ? TestLog.SMALL : new LogSettings(1L << 30, 1024);
            PowerLossRun run = new PowerLossRun(new PowerLossDisk(), settings, List.of());
            for (int start = 0; start < starts; start++) {
                run.start();
                for (int i = random.nextInt(8); i > 0; i--) {
                    run.append(5 + random.nextInt(random.nextBoolean() ? 2000 : 100), random.nextInt(100));
                    switch (random.nextInt(4)) {
                        case 0 -> run.sync();
                        case 1 -> run.flush();
                        default -> { }
                    }
                }
                run.flush();
                if (random.nextInt(4) == 0) {
                    run = run.crash();
                    continue;
                }
                PowerCut cut = run.disk.cutAt(random.nextInt(run.disk.calls() + 1));
                PowerLossRun.Expected expected = run.expectedAt(cut);
                List<DiskState> states = cut.usual(random);
                List<List<Rec>> found = new ArrayList<>();
                for (DiskState state : states) {
                    found.add(run.check(state, expected));
                }
                int next = random.nextInt(states.size());
                run = new PowerLossRun(states.get(next).disk(), settings, found.get(next));
            }
            return null;
        });
    }
}
