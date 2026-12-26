package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Which log files are deleted behind a checkpoint, and that a failure ends it (ADR-011, sections 6 and 9). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class LogDeletionTest {
    private static TableContent content(long minSeq, long maxSeq) {
        return new TableContent() {
            @Override
            public long minSeq() {
                return minSeq;
            }

            @Override
            public long maxSeq() {
                return maxSeq;
            }

            @Override
            public long timeOfMaxSeq() {
                return 1000 + maxSeq;
            }

            @Override
            public void writeTo(TableEntryHandler out) throws IOException {
                out.entry(new TableEntry.Deleted(maxSeq, new byte[] {'k'}));
            }
        };
    }

    /** Two records in each file, so the files begin at 1, 3, 5, 7 and 9. */
    private static TestLog.Started nineRecords(Directory disk) throws IOException {
        TestLog.Started log = TestLog.start(disk);
        log.append(300, 9);
        log.writer().sync();
        assertEquals(names(1, 3, 5, 7, 9), TestLog.logFiles(disk));
        return log;
    }

    private static List<String> names(long... firstSeqs) {
        return LongStream.of(firstSeqs).mapToObj(LogFormat::logName).toList();
    }

    private static void install(TestLog.Started log, long checkpoint) throws IOException {
        TableStore tables = log.log().tables();
        ListedTable table = tables.write(tables.newNumber(), content(tables.checkpoint() + 1, checkpoint), () -> false);
        tables.install(List.of(table), 1000 + checkpoint, 0);
    }

    /** The seqs of the records that a start applies. */
    private static List<Long> replayed(Directory disk) throws IOException {
        List<Long> seqs = new ArrayList<>();
        WriteAheadLog.open(disk, TestLog.SMALL, new RecordHandler() {
            @Override
            public void record(long seq, long time, int count, ByteBuffer effects) {
                seqs.add(seq);
            }

            @Override
            public void entry(TableEntry entry) {
                // The tables of this test say nothing.
            }
        });
        return seqs;
    }

    /** Planted M12. For every K; a power failure afterwards loses nothing above it. */
    @Test
    void aFileWithARecordAboveKStays() throws IOException {
        for (long k = 1; k <= 9; k++) {
            PowerLossDisk disk = new PowerLossDisk();
            TestLog.Started log = nineRecords(disk);
            install(log, k);
            log.writer().deleteThrough(k, () -> false);
            long last = k;
            List<String> expected = names(LongStream.of(1, 3, 5, 7, 9).filter(first -> first == 9 || first + 1 > last).toArray());
            assertEquals(expected, TestLog.logFiles(disk), "K = " + k);
            assertEquals(expected.size(), log.writer().segments());
            assertEquals(expected.stream().mapToLong(name -> disk.bytes(name).length).sum(), log.writer().logBytes());
            assertEquals(LongStream.rangeClosed(k + 1, 9).boxed().toList(), replayed(disk.afterPowerLoss()), "K = " + k);
        }
    }

    @Test
    void theOldestGoFirstAndTheDirectoryIsSyncedOnce() throws IOException {
        RecordingDisk disk = new RecordingDisk(new PowerLossDisk());
        TestLog.Started log = nineRecords(disk);
        int before = disk.calls().size();
        log.writer().deleteThrough(7, () -> false);
        assertEquals(List.of(Kind.DELETE, Kind.DELETE, Kind.DELETE, Kind.SYNC_DIRECTORY),
                disk.calls().subList(before, disk.calls().size()).stream().map(RecordingDisk.Call::kind).toList());
        assertEquals(names(1, 3, 5), disk.calls().subList(before, before + 3).stream().map(RecordingDisk.Call::name).toList());
        log.writer().deleteThrough(7, () -> false);
        assertEquals(before + 4, disk.calls().size(), "nothing left to do");
    }

    /** All records of the first file are in tables, but the second file's name is not safe yet. */
    @Test
    void aFileStaysUntilTheNextOneIsCompletelyCreated() throws Exception {
        PowerLossDisk disk = new PowerLossDisk();
        GatedDisk gate = new GatedDisk(disk);
        TestLog.Started log = TestLog.start(gate);
        log.append(300, 2);
        log.writer().sync();
        gate.hold(Kind.SYNC_DIRECTORY);
        CompletableFuture<Void> next = CompletableFuture.runAsync(() -> {
            try {
                log.append(300, 1);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        gate.awaitHeld();
        assertEquals(names(1, 3), TestLog.logFiles(disk));
        log.writer().deleteThrough(2, () -> false);
        assertEquals(names(1, 3), TestLog.logFiles(disk));
        gate.release();
        next.get();
        log.writer().deleteThrough(2, () -> false);
        assertEquals(names(3), TestLog.logFiles(disk));
    }

    @Test
    void nothingIsDeletedOnceItWasStopped() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.Started log = nineRecords(disk);
        int[] asked = {0};
        log.writer().deleteThrough(9, () -> asked[0]++ == 1);
        assertEquals(names(3, 5, 7, 9), TestLog.logFiles(disk), "stopped behind the first");
    }

    /** The deletion does not wait for the report of the failure: the log itself knows. */
    @Test
    void nothingIsDeletedAfterAFailureOfTheLog() throws IOException {
        for (boolean directory : new boolean[] {false, true}) {
            PowerLossDisk disk = new PowerLossDisk();
            TestLog.Started log = nineRecords(disk);
            install(log, 6);
            if (directory) {
                disk.failDirectorySyncs(1);
                assertThrows(IOException.class, () -> log.append(300, 2)); // starts the next file
            } else {
                disk.failSyncs(1);
                assertThrows(IOException.class, () -> log.writer().sync());
            }
            log.writer().deleteThrough(6, () -> false);
            assertTrue(TestLog.logFiles(disk).containsAll(names(1, 3, 5, 7, 9)), "directory: " + directory);
        }
    }

    /** The sync behind the rename would succeed, and the old manifest could still come back. */
    @Test
    void afterAFailedDirectorySyncOfTheLogNoManifestCounts() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.Started log = nineRecords(disk);
        TableStore tables = log.log().tables();
        ListedTable table = tables.write(tables.newNumber(), content(1, 6), () -> false);
        disk.failDirectorySyncs(1);
        assertThrows(IOException.class, () -> log.append(300, 2));
        assertThrows(IOException.class, () -> tables.install(List.of(table), 1006, 0));
        assertEquals(0, tables.checkpoint());
    }

    /** The next sync would say that the name of the new log file is safe, and it is not. */
    @Test
    void afterAFailedDirectorySyncOfAFlushNoLogFileIsStarted() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.Started log = TestLog.start(disk);
        log.append(300, 2);
        log.writer().sync();
        TableStore tables = log.log().tables();
        disk.failDirectorySyncs(1);
        assertThrows(IOException.class, () -> tables.write(tables.newNumber(), content(1, 2), () -> false));
        assertThrows(IOException.class, () -> log.append(300, 1));
    }
}
