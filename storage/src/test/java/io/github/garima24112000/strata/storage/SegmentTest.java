package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.FailingDisk;
import io.github.garima24112000.strata.faults.FailingDisk.Fault;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Call;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Log files: when a new one starts, and in which order it reaches the disk (ADR-004, section 2). */
class SegmentTest {
    /** Ten records of 445 bytes in files of at most 1,000: two in each. */
    private static RecordingDisk fiveFiles() throws IOException {
        RecordingDisk disk = new RecordingDisk(new PowerLossDisk());
        TestLog.start(disk).append(400, 10);
        return disk;
    }

    private static boolean isRecordWrite(Call call) {
        return call.kind() == Kind.WRITE && call.position() >= LogFormat.HEADER_BYTES;
    }

    @Test
    void aNewFileStartsWhenTheNextRecordWouldPassTheTarget() throws IOException {
        RecordingDisk disk = fiveFiles();
        assertEquals(List.of(1L, 3L, 5L, 7L, 9L), TestLog.logFiles(disk).stream().map(LogFormat::firstSeqOf).toList());
        disk.close();
        Started next = TestLog.start(disk);
        assertEquals(TestLog.records(400, 10), next.records());
        assertEquals(10, next.log().lastSeq());
        assertEquals(1010, next.log().lastTime());
        assertEquals(10, next.log().records());
    }

    @Test
    void aRecordLargerThanTheTargetHasAFileOfItsOwn() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        LogWriter writer = TestLog.start(disk).writer();
        List<Rec> records = List.of(Rec.of(1, 10), Rec.of(2, 5000), Rec.of(3, 10));
        for (Rec record : records) {
            writer.append(record);
        }
        writer.flush();
        assertEquals(List.of(1L, 2L, 3L), TestLog.logFiles(disk).stream().map(LogFormat::firstSeqOf).toList());
        assertEquals(records, TestLog.start(disk.afterProcessCrash()).records());

        // The first record of the log may be the large one; the empty file takes it.
        PowerLossDisk other = new PowerLossDisk();
        TestLog.start(other).append(5000, 1);
        assertEquals(1, TestLog.logFiles(other).size());
    }

    @Test
    void noRecordIsWrittenBeforeTheDirectoryIsSynced() throws IOException {
        Set<String> created = new HashSet<>();
        Set<String> headerSynced = new HashSet<>();
        Set<String> inSyncedDirectory = new HashSet<>();
        int recordWrites = 0;
        for (Call call : fiveFiles().calls()) {
            switch (call.kind()) {
                case CREATE -> created.add(call.name());
                case FORCE -> headerSynced.add(call.name());
                case SYNC_DIRECTORY -> inSyncedDirectory.addAll(created);
                default -> {
                    if (isRecordWrite(call)) {
                        assertTrue(headerSynced.contains(call.name()), "header not synced before a record: " + call);
                        assertTrue(inSyncedDirectory.contains(call.name()), "directory not synced before a record: " + call);
                        recordWrites++;
                    }
                }
            }
        }
        assertTrue(recordWrites >= 5, "writes seen: " + recordWrites);
    }

    @Test
    void onlyTheLastFileCanHoldUnsyncedRecords() throws IOException {
        Set<String> unsynced = new HashSet<>();
        int created = 0;
        for (Call call : fiveFiles().calls()) {
            switch (call.kind()) {
                case CREATE -> {
                    assertEquals(Set.of(), unsynced, "files with unsynced records when " + call.name() + " was created");
                    created++;
                }
                case FORCE -> unsynced.remove(call.name());
                default -> {
                    if (isRecordWrite(call)) {
                        unsynced.add(call.name());
                    }
                }
            }
        }
        assertEquals(5, created);
    }

    @Test
    void aRecordSaysWhatWasSyncedWhenItWasEncoded() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        LogWriter writer = TestLog.start(disk).writer();
        writer.append(Rec.of(1, 10));
        writer.flush();
        writer.append(Rec.of(2, 10));
        writer.sync(); // covers 1; 2 is not written yet
        assertEquals(1, writer.synced().seq());
        writer.append(Rec.of(3, 10));
        writer.flush();
        assertEquals(3, writer.written().seq());
        writer.sync();
        assertEquals(3, writer.synced().seq());
        writer.append(Rec.of(4, 10));
        writer.flush();
        ByteBuffer bytes = ByteBuffer.wrap(disk.bytes(LogFormat.logName(1)));
        long[] synced = new long[4];
        for (int i = 0; i < 4; i++) {
            synced[i] = bytes.getLong(TestLog.HEADER + i * 55 + 4 + 17);
        }
        assertEquals(List.of(0L, 0L, 1L, 3L), Arrays.stream(synced).boxed().toList());
    }

    @Test
    void aShortWriteIsCompleted() throws IOException {
        for (int call = 1; call <= 40; call++) {
            PowerLossDisk disk = new PowerLossDisk();
            TestLog.start(new FailingDisk(disk, call, Fault.SHORT_WRITE)).append(400, 10);
            assertEquals(TestLog.records(400, 10), TestLog.start(disk.afterProcessCrash()).records(), "short write at call " + call);
        }
    }

    @Test
    void theFirstFailureIsFinal() throws IOException {
        int calls = callsForFiveFiles();
        int firstStart = 4; // create, write the header, sync the file, sync the directory
        for (int call = firstStart + 1; call <= calls; call++) {
            PowerLossDisk disk = new PowerLossDisk();
            FailingDisk failing = new FailingDisk(disk, call, Fault.ERROR);
            Started started = TestLog.start(failing);
            LogWriter failed = started.writer();
            IOException failure = assertThrows(IOException.class, () -> {
                started.append(400, 10);
                failed.sync();
            }, "call " + call);
            assertTrue(failure.getMessage().startsWith("injected: "), failure.getMessage());
            int before = failing.calls();
            assertThrows(IllegalStateException.class, () -> failed.append(Rec.of(1, 10)));
            assertThrows(IllegalStateException.class, failed::flush);
            assertThrows(IllegalStateException.class, failed::sync);
            assertEquals(before, failing.calls(), "nothing is tried after a failure");
        }
    }

    private static int callsForFiveFiles() throws IOException {
        FailingDisk counting = new FailingDisk(new PowerLossDisk(), 0, Fault.ERROR);
        Started started = TestLog.start(counting);
        started.append(400, 10);
        started.writer().sync();
        return counting.calls();
    }

    @Test
    void nothingCountsAsSyncedWhileTheSyncIsStillRunning() throws Exception {
        FailingDisk disk = new FailingDisk(new PowerLossDisk(), 6, Fault.STALL); // 4 for the first start, 1 write
        Started started = TestLog.start(disk);
        started.append(10, 1);
        CompletableFuture<Void> sync = CompletableFuture.runAsync(() -> {
            try {
                started.writer().sync();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        disk.awaitStall();
        assertFalse(sync.isDone());
        disk.endStall();
        sync.get();
        assertEquals(1, started.writer().synced().seq());
    }
}
