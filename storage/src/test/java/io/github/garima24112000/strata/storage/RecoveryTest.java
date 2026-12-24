package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.FailingDisk;
import io.github.garima24112000.strata.faults.FailingDisk.Fault;
import io.github.garima24112000.strata.faults.FailingDisk.ProcessStopped;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** What a start does with the files it finds: the parts that need no engine (ADR-004, section 8). */
class RecoveryTest {
    private static final String FIRST = LogFormat.logName(1);
    private static final int HEADER = TestLog.HEADER;
    /** One file, whatever is written. */
    private static final LogSettings ONE_FILE = new LogSettings(1L << 30, 1024);

    /** A synced disk that holds one file with these bytes. */
    private static PowerLossDisk disk(byte[]... parts) {
        PowerLossDisk disk = new PowerLossDisk();
        disk.put(FIRST, TestLog.join(parts));
        return disk;
    }

    /** The start must refuse, name the place, and change nothing. */
    private static DamagedLogException assertStops(PowerLossDisk disk, String file, long offset, long seq) throws IOException {
        RecordingDisk recording = new RecordingDisk(disk);
        DamagedLogException stop = assertThrows(DamagedLogException.class, () -> TestLog.start(recording, ONE_FILE));
        assertEquals(List.of(file, offset, seq), List.of(stop.file(), stop.offset(), stop.expectedSeq()), stop.getMessage());
        assertEquals(List.of(), recording.calls(), "a refused start changes nothing");
        return stop;
    }

    @Test
    void aNewDirectoryGetsAnEmptyLog() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Started first = TestLog.start(disk);
        assertEquals(List.of(), first.records());
        assertEquals(0, first.log().lastSeq());
        assertNull(first.log().cut());
        assertEquals(List.of(FIRST), disk.list());
        // An empty log is a log: the next start keeps it.
        PowerLossDisk next = disk.afterPowerLoss();
        TestLog.start(next).append(10, 1);
        assertEquals(TestLog.identityOf(disk.bytes(FIRST)), TestLog.identityOf(next.bytes(FIRST)));
    }

    @Test
    void aTornEndIsCutAndReported() throws IOException {
        PowerLossDisk whole = new PowerLossDisk();
        TestLog.start(whole).append(20, 3);
        byte[] bytes = whole.bytes(FIRST);
        int third = HEADER + 2 * 65;
        assertEquals(third + 65, bytes.length);
        for (int length = third + 1; length < bytes.length; length++) {
            PowerLossDisk disk = disk(Arrays.copyOf(bytes, length));
            Started started = TestLog.start(disk);
            assertEquals(TestLog.records(20, 2), started.records(), "cut at " + length);
            LogCut cut = started.log().cut();
            assertEquals(List.of(FIRST, (long) third, 3L, (long) length - third),
                    List.of(cut.file(), cut.offset(), cut.seq(), cut.bytes()));
            SegmentHeader copy = TestLog.headerOf(disk.bytes(FIRST));
            assertNotEquals(TestLog.fileValueOf(bytes), copy.fileValue());
            assertEquals(TestLog.identityOf(bytes), copy.log());
            assertArrayEquals(TestLog.copiedTo(copy, Arrays.copyOf(bytes, third)), disk.bytes(FIRST));

            // The seq of the cut record goes to the next write.
            started.append(20, 1);
            Started next = TestLog.start(disk.afterProcessCrash());
            assertEquals(TestLog.records(20, 3), next.records());
            assertNull(next.log().cut());
        }
    }

    @Test
    void anEndOfOtherBytesIsCut() throws IOException {
        PowerLossDisk whole = new PowerLossDisk();
        TestLog.start(whole).append(20, 2);
        for (byte[] end : List.of(new byte[1], new byte[3], new byte[4], new byte[5000], "garbage".getBytes())) {
            Started started = TestLog.start(disk(whole.bytes(FIRST), end));
            assertEquals(TestLog.records(20, 2), started.records());
            assertEquals(end.length, started.log().cut().bytes());
        }
    }

    @Test
    void damageInAnEarlierFileStopsTheStart() throws IOException {
        PowerLossDisk whole = new PowerLossDisk();
        TestLog.start(whole).append(400, 5); // files with seqs 1-2, 3-4 and 5
        String second = LogFormat.logName(3);
        // The last record of the file, with nothing behind it in the file, and the one before it.
        for (int record = 0; record < 2; record++) {
            int offset = HEADER + record * 445;
            PowerLossDisk disk = whole.afterProcessCrash();
            byte[] bytes = whole.bytes(second);
            bytes[offset + 200]++;
            disk.put(second, bytes);
            assertStops(disk, second, offset, 3 + record);
        }
        // Cut inside a record, and exactly between two: then the next file starts too late.
        PowerLossDisk torn = whole.afterProcessCrash();
        torn.put(second, Arrays.copyOf(whole.bytes(second), HEADER + 445 + 100));
        assertStops(torn, second, HEADER + 445, 4);
        PowerLossDisk shorter = whole.afterProcessCrash();
        shorter.put(second, Arrays.copyOf(whole.bytes(second), HEADER + 445));
        assertStops(shorter, LogFormat.logName(5), 0, 4);
        // Its header.
        PowerLossDisk header = whole.afterProcessCrash();
        byte[] bytes = whole.bytes(second);
        bytes[30]++;
        header.put(second, bytes);
        assertStops(header, second, 0, 3);
    }

    @Test
    void aFileBeforeAnUnfinishedOneIsAnEarlierFile() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk).append(20, 2);
        disk.put(LogFormat.logName(3), new byte[10]); // its creation was interrupted
        byte[] good = disk.bytes(FIRST);
        assertEquals(TestLog.records(20, 2), TestLog.start(disk.afterProcessCrash()).records());

        byte[] bad = good.clone();
        bad[bad.length - 1]++;
        disk.put(FIRST, bad);
        assertStops(disk.afterProcessCrash(), FIRST, HEADER + 65, 2);

        disk.put(FIRST, Arrays.copyOf(good, HEADER + 65));
        assertStops(disk.afterProcessCrash(), LogFormat.logName(3), 0, 2);
    }

    @Test
    void aMissingFileStopsTheStart() throws IOException {
        PowerLossDisk whole = new PowerLossDisk();
        TestLog.start(whole).append(400, 6);
        PowerLossDisk noFirst = whole.afterProcessCrash();
        noFirst.delete(FIRST);
        assertStops(noFirst, LogFormat.logName(3), 0, 1);
        PowerLossDisk noSecond = whole.afterProcessCrash();
        noSecond.delete(LogFormat.logName(3));
        assertStops(noSecond, LogFormat.logName(5), 0, 3);
        PowerLossDisk renamed = whole.afterProcessCrash();
        renamed.rename(LogFormat.logName(5), LogFormat.logName(7));
        assertStops(renamed, LogFormat.logName(7), 0, 7);
    }

    /** Records 1 and 2 were synced before 3 was encoded, and 3 says so. */
    private static byte[] twoSyncedAndAThird() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(20, 2);
        started.writer().sync();
        started.append(20, 1);
        return disk.bytes(FIRST);
    }

    @Test
    void damageBelowTheSyncedPointStopsTheStart() throws IOException {
        byte[] good = twoSyncedAndAThird();
        for (int at = HEADER; at < HEADER + 2 * 65; at++) {
            byte[] bytes = good.clone();
            bytes[at] ^= 0x40;
            int record = (at - HEADER) / 65;
            DamagedLogException stop = assertStops(disk(bytes), FIRST, HEADER + record * 65, 1 + record);
            assertTrue(stop.getMessage().contains("the record of seq 3 at offset " + (HEADER + 2 * 65)
                    + " says that everything up to seq 2 had been synced"), stop.getMessage());
        }
    }

    /** A power failure can lose one page of a batch and keep the next: a valid record behind a bad one proves nothing. */
    @Test
    void aHoleInABatchThatWasNeverSyncedIsCut() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(20, 2);
        started.writer().sync();
        started.append(20, 3); // 3, 4 and 5 all say: synced through 2
        byte[] bytes = disk.bytes(FIRST);
        Arrays.fill(bytes, HEADER + 2 * 65, HEADER + 3 * 65, (byte) 0);
        Started next = TestLog.start(disk(bytes));
        assertEquals(TestLog.records(20, 2), next.records());
        assertEquals(3 * 65, next.log().cut().bytes());
    }

    @Test
    void aRightChecksumOnAnImpossibleRecordStopsTheStart() throws IOException {
        byte[] good = twoSyncedAndAThird();
        SegmentHeader file = TestLog.headerOf(good);
        byte[] effects = new byte[10];
        for (byte[] impossible : List.of(
                TestLog.raw(file, 1, 5, 2000, 0, 1, effects), // seq 5 after 3
                TestLog.raw(file, 1, 3, 2000, 0, 1, effects), // seq 3 twice
                TestLog.raw(file, 1, 4, 1002, 0, 1, effects), // earlier than seq 3
                TestLog.raw(file, 1, 4, 2000, 4, 1, effects), // says that it is synced itself
                TestLog.raw(file, 1, 4, 2000, 0, 0, effects))) { // no effect
            assertStops(disk(good, impossible), FIRST, good.length, 4);
        }
    }

    // ---- the search inside values

    /**
     * A log whose last record, seq 3, holds a value and is then cut {@code missing} bytes before its end.
     *
     * @param value makes the value, for the header of the file it will stand in
     */
    private static byte[] interruptedWriteOf(byte[] synced, Function<SegmentHeader, byte[]> value, int missing) throws IOException {
        PowerLossDisk disk = disk(synced);
        LogWriter writer = TestLog.start(disk, ONE_FILE).writer();
        writer.append(new Rec(3, 1003, 1, value.apply(TestLog.headerOf(disk.bytes(FIRST)))));
        writer.flush();
        byte[] bytes = disk.bytes(FIRST);
        return Arrays.copyOf(bytes, bytes.length - missing);
    }

    private static byte[] twoRecords() throws IOException {
        return Arrays.copyOf(twoSyncedAndAThird(), HEADER + 2 * 65);
    }

    @Test
    void aForgedRecordInsideAValueIsCutNotDamage() throws IOException {
        byte[] log = twoRecords();
        LogIdentity id = TestLog.identityOf(log);
        byte[] padding = new byte[60]; // room for one record, so seq 4 is plausible here
        // Everything a client can know or choose is right: seq 3 is being written, and this "seq 4" says 3 was synced. Even the
        // checksum is right. Only the secret is missing, or one bit of it is wrong.
        for (LogIdentity guess : List.of(new LogIdentity(id.logId(), 0, 0),
                new LogIdentity(id.logId(), id.secret0() ^ 1, id.secret1()),
                new LogIdentity(id.logId(), id.secret0(), id.secret1() ^ (1L << 63)))) {
            byte[] bytes = interruptedWriteOf(log, file -> TestLog.join(padding,
                    TestLog.raw(new SegmentHeader(1, 0, guess, file.fileValue()), 1, 4, 5000, 3, 1, new byte[20]), padding), 30);
            Started started = TestLog.start(disk(bytes), ONE_FILE);
            assertEquals(TestLog.records(20, 2), started.records());
            assertEquals(3, started.log().cut().seq());
            assertEquals(bytes.length - log.length, started.log().cut().bytes());
        }

        // The same bytes with the right secret do stop the start: nothing else gave the forgery away.
        byte[] bytes = interruptedWriteOf(log,
                file -> TestLog.join(padding, TestLog.raw(file, 1, 4, 5000, 3, 1, new byte[20]), padding), 30);
        assertStops(disk(bytes), FIRST, log.length, 3);
    }

    /** The tag covers what a later record says about the disk, so it proves that also when its own effects are damaged. */
    @Test
    void aLaterRecordWithDamagedEffectsStillProvesDamage() throws IOException {
        byte[] bytes = twoSyncedAndAThird();
        bytes[HEADER + 65 + 40]++; // in the effects of seq 2
        bytes[HEADER + 2 * 65 + 40]++; // in the effects of seq 3
        assertStops(disk(bytes), FIRST, HEADER + 65, 2);
    }

    /** A power failure can keep a record's checksum and lose its tag, so a wrong tag alone is an interrupted write. */
    @Test
    void aRecordWithoutItsTagIsCut() throws IOException {
        byte[] bytes = Arrays.copyOf(twoSyncedAndAThird(), HEADER + 3 * 65);
        Arrays.fill(bytes, bytes.length - 8, bytes.length, (byte) 0);
        Started started = TestLog.start(disk(bytes), ONE_FILE);
        assertEquals(TestLog.records(20, 2), started.records());
        assertEquals("the record's tag is wrong", started.log().cut().reason());
    }

    /** Records of this very log inside a value: a client may store a copy of a log file. */
    @Test
    void aRecordThatCannotBeALaterOneProvesNothing() throws IOException {
        byte[] log = twoRecords();
        byte[] padding = new byte[60];
        byte[] effects = new byte[20];
        for (Function<SegmentHeader, byte[]> record : List.<Function<SegmentHeader, byte[]>>of(
                file -> TestLog.raw(file, 1, 3, 5000, 2, 1, effects), // not after the bad record
                file -> TestLog.raw(file, 1, 4, 5000, 2, 1, effects), // says nothing about seq 3
                file -> TestLog.raw(file, 1, 4, 5000, 4, 1, effects), // synced itself
                file -> TestLog.raw(file, 1, 4, 1001, 3, 1, effects), // before the last good record (time 1002)
                file -> TestLog.raw(file, 1, 6, 5000, 3, 1, effects), // no room for 3, 4 and 5 before it
                file -> TestLog.raw(file, 1, 4, 5000, 3, 0, effects), // no effect
                file -> TestLog.raw(file, 2, 4, 5000, 3, 1, effects), // another type
                file -> TestLog.raw(file, 1, 4, 5000, 3, 1, new byte[4]), // shorter than any record
                file -> TestLog.copiedTo(file, log))) { // the log so far
            byte[] bytes = interruptedWriteOf(log, file -> TestLog.join(padding, record.apply(file), padding), 30);
            assertEquals(TestLog.records(20, 2), TestLog.start(disk(bytes), ONE_FILE).records());
        }
    }

    /** Each forged record says it is as long as the rest of the file; reading each one whole would read terabytes. */
    @Test
    void aValueFullOfForgedRecordsIsSearchedInBoundedWork() throws IOException {
        byte[] log = twoRecords();
        int forgeries = 200_000;
        ByteBuffer value = ByteBuffer.allocate(60 + forgeries * 50);
        value.position(60);
        for (int i = 0; i < forgeries; i++) {
            int start = value.position();
            value.putInt(value.capacity() - start - 100).put((byte) 1).putLong(4).putLong(5000).putLong(3).putInt(1);
            value.position(start + 50);
        }
        RecordingDisk disk = new RecordingDisk(disk(interruptedWriteOf(log, file -> value.array(), 30)));
        assertEquals(TestLog.records(20, 2), TestLog.start(disk, new LogSettings(1L << 30, 1 << 20)).records());
        long limit = 2L * value.capacity() + 12L * forgeries + (2 << 20); // the search, the last file's copy, two buffers
        assertTrue(disk.bytesRead() <= limit, disk.bytesRead() + " bytes read, at most " + limit + " expected");
        assertTrue(disk.bytesRead() >= value.capacity() + 12L * (forgeries - 10), "the forgeries were looked at");
    }

    // ---- blocks of deleted files

    /**
     * A log of records 1 to 3 loses 2 and 3 in a power failure. The next start copies record 1 to a new file, which frees the
     * blocks of the old one, and 2 and 3 are written again. Another power failure loses the new record 3, and the file
     * system shows the freed block with the old record 3 in its place.
     *
     * @param later how much later than the old records the new ones are
     */
    private static byte[] oldThirdRecordBehindTheNewSecond(long later, long synced) throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk, ONE_FILE).append(20, 1);
        byte[] first = disk.bytes(FIRST);
        byte[] oldThird = TestLog.raw(TestLog.headerOf(first), 1, 3, 1003, synced, 1, new byte[20]);

        PowerLossDisk next = disk.afterProcessCrash();
        LogWriter writer = TestLog.start(next, ONE_FILE).writer();
        writer.append(new Rec(2, 1003 + later, 1, new byte[20]));
        writer.flush();
        return TestLog.join(next.bytes(FIRST), oldThird);
    }

    @Test
    void anOldRecordInAFreedBlockIsJunk() throws IOException {
        for (long later : new long[] {0, 1000}) { // without the file's value in the tag: accepted, and refused as damage
            byte[] bytes = oldThirdRecordBehindTheNewSecond(later, 0);
            Started started = TestLog.start(disk(bytes), ONE_FILE);
            assertEquals(List.of(Rec.of(1, 20), new Rec(2, 1003 + later, 1, new byte[20])), started.records());
            assertEquals("the record's tag is wrong", started.log().cut().reason());
            assertEquals(3, started.log().cut().seq());
        }
    }

    /** The old record says that seq 2 had been synced. That was true of the old seq 2, not of the one that is torn here. */
    @Test
    void anOldRecordInAFreedBlockProvesNoDamage() throws IOException {
        byte[] bytes = oldThirdRecordBehindTheNewSecond(0, 2);
        Arrays.fill(bytes, HEADER + 65, HEADER + 65 + 30, (byte) 0);
        assertEquals(TestLog.records(20, 1), TestLog.start(disk(bytes), ONE_FILE).records());
    }

    @Test
    void everyFileHasAValueOfItsOwn() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Set<Long> values = new HashSet<>();
        int files = 0;
        for (int start = 0; start < 4; start++) {
            TestLog.start(disk).append(400, 3);
            for (String name : TestLog.logFiles(disk)) {
                values.add(TestLog.fileValueOf(disk.bytes(name)));
            }
            files = TestLog.logFiles(disk).size();
            disk = disk.afterProcessCrash();
        }
        assertEquals(6, files);
        assertEquals(files + 3, values.size(), "each start but the first gives the last file a new value");
    }

    /** A new file whose header was not synced can show the block of a deleted log file, which begins with a whole header. */
    @Test
    void theHeaderOfADeletedFileInANewOneIsAnInterruptedCreation() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk).append(400, 2);
        SegmentHeader first = TestLog.headerOf(disk.bytes(FIRST));
        LogIdentity other = new LogIdentity(1, 2, 3);
        for (SegmentHeader left : List.of(first, // of a file with another first seq
                new SegmentHeader(3, 500, first.log(), 9), // of the same name, from before a cut
                new SegmentHeader(3, 1002, other, 9))) { // of another log
            PowerLossDisk next = disk.afterProcessCrash();
            next.put(LogFormat.logName(3), left.encode().array());
            Started started = TestLog.start(next);
            assertEquals(TestLog.records(400, 2), started.records());
            started.append(400, 2);
            assertEquals(TestLog.records(400, 4), TestLog.start(next.afterProcessCrash()).records());
        }
        // As the only file: the log begins again.
        PowerLossDisk alone = disk(new SegmentHeader(7, 1000, other, 9).encode().array());
        TestLog.start(alone).append(400, 1);
        assertEquals(TestLog.records(400, 1), TestLog.start(alone.afterProcessCrash()).records());
    }

    /** Found by {@code LogProperties.everyPowerFailureLeavesWhatWasSynced}: garbage in the place of the format version. */
    @Test
    void aTornHeaderOfAnUnfinishedFileIsRemoved() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk).append(400, 2);
        byte[] header = SegmentHeader.forNewFile(3, 1002, TestLog.identityOf(disk.bytes(FIRST))).encode().array();
        for (int right = 0; right < HEADER; right++) { // right up to here, then garbage: as a number, a very new version
            byte[] torn = header.clone();
            Arrays.fill(torn, right, HEADER, (byte) 0x6c);
            PowerLossDisk next = disk.afterProcessCrash();
            next.put(LogFormat.logName(3), torn);
            assertEquals(TestLog.records(400, 2), TestLog.start(next).records(), "garbage from byte " + right);
            assertEquals(List.of(FIRST), next.list());
        }
    }

    // ---- rewriting the last file

    @Test
    void recordsThatNeverReachedTheDiskAreWrittenAgain() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(10_000, 2);
        started.writer().sync();
        started.append(10_000, 2);
        disk.failSyncs(1);
        assertThrows(IOException.class, started.writer()::sync);

        // Only the process restarts: 3 and 4 can be read, but they are in the system's memory only, and it thinks they are written.
        PowerLossDisk restarted = disk.afterProcessCrash();
        Started second = TestLog.start(restarted, ONE_FILE);
        assertEquals(TestLog.records(10_000, 4), second.records());
        second.append(10_000, 1);
        second.writer().sync();

        // 5 was synced and acknowledged. It must not stand behind a hole.
        assertEquals(TestLog.records(10_000, 5), TestLog.start(restarted.afterPowerLoss(), ONE_FILE).records());
    }

    @Test
    void whatAnInterruptedRewriteLeftIsRemoved() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk).append(20, 2);
        disk.put(LogFormat.temporaryName(FIRST), new byte[70]);
        disk.put("notes.tmp", new byte[7]); // not ours
        PowerLossDisk next = disk.afterProcessCrash();
        next.usableBytes(HEADER + 2 * 65 - 70); // enough once the old copy is gone
        assertEquals(TestLog.records(20, 2), TestLog.start(next).records());
        assertEquals(List.of("notes.tmp", FIRST), next.list());
    }

    @Test
    void withoutRoomForTheCopyTheStartIsRefused() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        TestLog.start(disk).append(20, 2);
        PowerLossDisk full = disk.afterProcessCrash();
        full.usableBytes(100);
        RecordingDisk recording = new RecordingDisk(full);
        StartRefusedException refused = assertThrows(StartRefusedException.class, () -> TestLog.start(recording));
        assertTrue(refused.getMessage().contains("102 bytes are missing"), refused.getMessage());
        assertEquals(List.of(), recording.calls());
    }

    // ---- crash points

    /** Two starts with writes, new files and a rewrite. Returns the last seq that was synced before it stopped. */
    private static long run(Directory disk, long[] synced) throws IOException {
        for (int round = 0; round < 2; round++) {
            Started started = TestLog.start(disk);
            for (int batch = 0; batch < 3; batch++) {
                started.append(400, 2);
                started.writer().sync();
                synced[0] = started.writer().synced().seq();
            }
            started.append(400, 1); // never synced by the test
            disk.close();
        }
        return synced[0];
    }

    @Test
    void theNextStartIsRightAfterAStopAtAnyCall() throws IOException {
        FailingDisk counting = new FailingDisk(new PowerLossDisk(), 0, Fault.STOP);
        assertEquals(13, run(counting, new long[1]));
        for (Fault fault : List.of(Fault.STOP, Fault.STOP_HALF_WAY)) {
            for (int call = 1; call <= counting.calls(); call++) {
                String where = fault + " at call " + call;
                PowerLossDisk disk = new PowerLossDisk();
                FailingDisk stopping = new FailingDisk(disk, call, fault);
                long[] synced = {0};
                assertThrows(ProcessStopped.class, () -> run(stopping, synced), where);
                for (PowerLossDisk next : List.of(disk.afterProcessCrash(), disk.afterPowerLoss())) {
                    Started started = TestLog.start(next);
                    int found = started.records().size();
                    assertEquals(TestLog.records(400, found), started.records(), where);
                    assertTrue(found >= synced[0], where + ": " + found + " records, but " + synced[0] + " were synced");
                    // And it can go on, and be stopped again.
                    started.append(400, 3);
                    started.writer().sync();
                    assertEquals(TestLog.records(400, found + 3), TestLog.start(next.afterPowerLoss()).records(), where);
                }
            }
        }
    }

    /** The system may put a renamed or deleted name on the disk without being asked, so both must be fine. */
    @Test
    void aStoppedStartCanBeRepeatedAtAnyCall() throws IOException {
        PowerLossDisk before = new PowerLossDisk();
        TestLog.start(before).append(400, 5);
        byte[] last = before.bytes(LogFormat.logName(5));
        before.put(LogFormat.logName(5), Arrays.copyOf(last, last.length - 1)); // seq 5 is torn
        before.put(LogFormat.temporaryName(LogFormat.logName(3)), new byte[20]);
        FailingDisk counting = new FailingDisk(before.afterProcessCrash(), 0, Fault.STOP);
        TestLog.start(counting);
        assertTrue(counting.calls() >= 6, "calls: " + counting.calls());
        for (int call = 1; call <= counting.calls(); call++) {
            PowerLossDisk disk = before.afterProcessCrash();
            FailingDisk stopping = new FailingDisk(disk, call, Fault.STOP_HALF_WAY);
            assertThrows(ProcessStopped.class, () -> TestLog.start(stopping));
            for (PowerLossDisk next : List.of(disk.afterProcessCrash(), disk.afterPowerLoss())) {
                assertEquals(TestLog.records(400, 4), TestLog.start(next).records(), "stopped at call " + call);
            }
        }
    }
}
