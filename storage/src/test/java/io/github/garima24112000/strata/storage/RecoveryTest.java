package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.FailingDisk.Fault;
import io.github.garima24112000.strata.storage.FailingDisk.ProcessStopped;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What a start does with the files it finds: the parts that need no engine (ADR-004, section 8). */
class RecoveryTest {
    private static final String FIRST = LogFormat.logName(1);
    /** One file, whatever is written. */
    private static final LogSettings ONE_FILE = new LogSettings(1L << 30, 1024);

    /** A synced disk that holds one file with these bytes. */
    private static ForgetfulDisk disk(byte[]... parts) {
        ForgetfulDisk disk = new ForgetfulDisk();
        disk.put(FIRST, TestLog.join(parts));
        return disk;
    }

    /** The start must refuse, name the place, and change nothing. */
    private static DamagedLogException assertStops(ForgetfulDisk disk, String file, long offset, long seq) throws IOException {
        RecordingDisk recording = new RecordingDisk(disk);
        DamagedLogException stop = assertThrows(DamagedLogException.class, () -> TestLog.start(recording, ONE_FILE));
        assertEquals(List.of(file, offset, seq), List.of(stop.file(), stop.offset(), stop.expectedSeq()), stop.getMessage());
        assertEquals(List.of(), recording.calls(), "a refused start changes nothing");
        return stop;
    }

    @Test
    void aNewDirectoryGetsAnEmptyLog() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        Started first = TestLog.start(disk);
        assertEquals(List.of(), first.records());
        assertEquals(0, first.log().lastSeq());
        assertNull(first.log().cut());
        assertEquals(List.of(FIRST), disk.list());
        // An empty log is a log: the next start keeps it.
        ForgetfulDisk next = disk.afterPowerLoss();
        TestLog.start(next).append(10, 1);
        assertEquals(TestLog.identityOf(disk.bytes(FIRST)), TestLog.identityOf(next.bytes(FIRST)));
    }

    @Test
    void aTornEndIsCutAndReported() throws IOException {
        ForgetfulDisk whole = new ForgetfulDisk();
        TestLog.start(whole).append(20, 3);
        byte[] bytes = whole.bytes(FIRST);
        int third = 64 + 2 * 65;
        assertEquals(third + 65, bytes.length);
        for (int length = third + 1; length < bytes.length; length++) {
            ForgetfulDisk disk = disk(Arrays.copyOf(bytes, length));
            Started started = TestLog.start(disk);
            assertEquals(TestLog.records(20, 2), started.records(), "cut at " + length);
            LogCut cut = started.log().cut();
            assertEquals(List.of(FIRST, (long) third, 3L, (long) length - third),
                    List.of(cut.file(), cut.offset(), cut.seq(), cut.bytes()));
            assertArrayEquals(Arrays.copyOf(bytes, third), disk.bytes(FIRST));

            // The seq of the cut record goes to the next write.
            started.append(20, 1);
            Started next = TestLog.start(disk.afterProcessCrash());
            assertEquals(TestLog.records(20, 3), next.records());
            assertNull(next.log().cut());
        }
    }

    @Test
    void anEndOfOtherBytesIsCut() throws IOException {
        ForgetfulDisk whole = new ForgetfulDisk();
        TestLog.start(whole).append(20, 2);
        for (byte[] end : List.of(new byte[1], new byte[3], new byte[4], new byte[5000], "garbage".getBytes())) {
            Started started = TestLog.start(disk(whole.bytes(FIRST), end));
            assertEquals(TestLog.records(20, 2), started.records());
            assertEquals(end.length, started.log().cut().bytes());
        }
    }

    @Test
    void damageInAnEarlierFileStopsTheStart() throws IOException {
        ForgetfulDisk whole = new ForgetfulDisk();
        TestLog.start(whole).append(400, 5); // files with seqs 1-2, 3-4 and 5
        String second = LogFormat.logName(3);
        // The last record of the file, with nothing behind it in the file, and the one before it.
        for (int record = 0; record < 2; record++) {
            int offset = 64 + record * 445;
            ForgetfulDisk disk = whole.afterProcessCrash();
            byte[] bytes = whole.bytes(second);
            bytes[offset + 200]++;
            disk.put(second, bytes);
            assertStops(disk, second, offset, 3 + record);
        }
        // Cut inside a record, and exactly between two: then the next file starts too late.
        ForgetfulDisk torn = whole.afterProcessCrash();
        torn.put(second, Arrays.copyOf(whole.bytes(second), 64 + 445 + 100));
        assertStops(torn, second, 64 + 445, 4);
        ForgetfulDisk shorter = whole.afterProcessCrash();
        shorter.put(second, Arrays.copyOf(whole.bytes(second), 64 + 445));
        assertStops(shorter, LogFormat.logName(5), 0, 4);
        // Its header.
        ForgetfulDisk header = whole.afterProcessCrash();
        byte[] bytes = whole.bytes(second);
        bytes[30]++;
        header.put(second, bytes);
        assertStops(header, second, 0, 3);
    }

    @Test
    void aFileBeforeAnUnfinishedOneIsAnEarlierFile() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        TestLog.start(disk).append(20, 2);
        disk.put(LogFormat.logName(3), new byte[10]); // its creation was interrupted
        byte[] good = disk.bytes(FIRST);
        assertEquals(TestLog.records(20, 2), TestLog.start(disk.afterProcessCrash()).records());

        byte[] bad = good.clone();
        bad[bad.length - 1]++;
        disk.put(FIRST, bad);
        assertStops(disk.afterProcessCrash(), FIRST, 64 + 65, 2);

        disk.put(FIRST, Arrays.copyOf(good, 64 + 65));
        assertStops(disk.afterProcessCrash(), LogFormat.logName(3), 0, 2);
    }

    @Test
    void aMissingFileStopsTheStart() throws IOException {
        ForgetfulDisk whole = new ForgetfulDisk();
        TestLog.start(whole).append(400, 6);
        ForgetfulDisk noFirst = whole.afterProcessCrash();
        noFirst.delete(FIRST);
        assertStops(noFirst, LogFormat.logName(3), 0, 1);
        ForgetfulDisk noSecond = whole.afterProcessCrash();
        noSecond.delete(LogFormat.logName(3));
        assertStops(noSecond, LogFormat.logName(5), 0, 3);
        ForgetfulDisk renamed = whole.afterProcessCrash();
        renamed.rename(LogFormat.logName(5), LogFormat.logName(7));
        assertStops(renamed, LogFormat.logName(7), 0, 7);
    }

    /** Records 1 and 2 were synced before 3 was encoded, and 3 says so. */
    private static byte[] twoSyncedAndAThird() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(20, 2);
        started.writer().sync();
        started.append(20, 1);
        return disk.bytes(FIRST);
    }

    @Test
    void damageBelowTheSyncedPointStopsTheStart() throws IOException {
        byte[] good = twoSyncedAndAThird();
        for (int at = 64; at < 64 + 2 * 65; at++) {
            byte[] bytes = good.clone();
            bytes[at] ^= 0x40;
            int record = (at - 64) / 65;
            DamagedLogException stop = assertStops(disk(bytes), FIRST, 64 + record * 65, 1 + record);
            assertTrue(stop.getMessage().contains("the record of seq 3 at offset " + (64 + 2 * 65)
                    + " says that everything up to seq 2 had been synced"), stop.getMessage());
        }
    }

    /** A power failure can lose one page of a batch and keep the next: a valid record behind a bad one proves nothing. */
    @Test
    void aHoleInABatchThatWasNeverSyncedIsCut() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(20, 2);
        started.writer().sync();
        started.append(20, 3); // 3, 4 and 5 all say: synced through 2
        byte[] bytes = disk.bytes(FIRST);
        Arrays.fill(bytes, 64 + 2 * 65, 64 + 3 * 65, (byte) 0);
        Started next = TestLog.start(disk(bytes));
        assertEquals(TestLog.records(20, 2), next.records());
        assertEquals(3 * 65, next.log().cut().bytes());
    }

    @Test
    void aRightChecksumOnAnImpossibleRecordStopsTheStart() throws IOException {
        byte[] good = twoSyncedAndAThird();
        LogIdentity id = TestLog.identityOf(good);
        byte[] effects = new byte[10];
        for (byte[] impossible : List.of(
                TestLog.raw(id, 1, 5, 2000, 0, 1, effects), // seq 5 after 3
                TestLog.raw(id, 1, 3, 2000, 0, 1, effects), // seq 3 twice
                TestLog.raw(id, 1, 4, 1002, 0, 1, effects), // earlier than seq 3
                TestLog.raw(id, 1, 4, 2000, 4, 1, effects), // says that it is synced itself
                TestLog.raw(id, 1, 4, 2000, 0, 0, effects))) { // no effect
            assertStops(disk(good, impossible), FIRST, good.length, 4);
        }
    }

    // ---- the search inside values

    /** A log whose last record, seq 3, holds {@code value} and is then cut {@code missing} bytes before its end. */
    private static byte[] interruptedWriteOf(byte[] synced, byte[] value, int missing) throws IOException {
        ForgetfulDisk disk = disk(synced);
        LogWriter writer = TestLog.start(disk, ONE_FILE).writer();
        writer.append(new Rec(3, 1003, 1, value));
        writer.flush();
        byte[] bytes = disk.bytes(FIRST);
        return Arrays.copyOf(bytes, bytes.length - missing);
    }

    private static byte[] twoRecords() throws IOException {
        return Arrays.copyOf(twoSyncedAndAThird(), 64 + 2 * 65);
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
            byte[] forged = TestLog.raw(guess, 1, 4, 5000, 3, 1, new byte[20]);
            byte[] bytes = interruptedWriteOf(log, TestLog.join(padding, forged, padding), 30);
            Started started = TestLog.start(disk(bytes), ONE_FILE);
            assertEquals(TestLog.records(20, 2), started.records());
            assertEquals(3, started.log().cut().seq());
            assertEquals(bytes.length - log.length, started.log().cut().bytes());
        }

        // The same bytes with the right secret do stop the start: nothing else gave the forgery away.
        byte[] real = TestLog.raw(id, 1, 4, 5000, 3, 1, new byte[20]);
        byte[] bytes = interruptedWriteOf(log, TestLog.join(padding, real, padding), 30);
        assertStops(disk(bytes), FIRST, log.length, 3);
    }

    /** The tag covers what a later record says about the disk, so it proves that also when its own effects are damaged. */
    @Test
    void aLaterRecordWithDamagedEffectsStillProvesDamage() throws IOException {
        byte[] bytes = twoSyncedAndAThird();
        bytes[64 + 65 + 40]++; // in the effects of seq 2
        bytes[64 + 2 * 65 + 40]++; // in the effects of seq 3
        assertStops(disk(bytes), FIRST, 64 + 65, 2);
    }

    /** A power failure can keep a record's checksum and lose its tag, so a wrong tag alone is an interrupted write. */
    @Test
    void aRecordWithoutItsTagIsCut() throws IOException {
        byte[] bytes = Arrays.copyOf(twoSyncedAndAThird(), 64 + 3 * 65);
        Arrays.fill(bytes, bytes.length - 8, bytes.length, (byte) 0);
        Started started = TestLog.start(disk(bytes), ONE_FILE);
        assertEquals(TestLog.records(20, 2), started.records());
        assertEquals("the record's tag is wrong", started.log().cut().reason());
    }

    /** Records of this very log inside a value: a client may store a copy of a log file. */
    @Test
    void aRecordThatCannotBeALaterOneProvesNothing() throws IOException {
        byte[] log = twoRecords();
        LogIdentity id = TestLog.identityOf(log);
        byte[] padding = new byte[60];
        byte[] effects = new byte[20];
        for (byte[] record : List.of(
                TestLog.raw(id, 1, 3, 5000, 2, 1, effects), // not after the bad record
                TestLog.raw(id, 1, 4, 5000, 2, 1, effects), // says nothing about seq 3
                TestLog.raw(id, 1, 4, 5000, 4, 1, effects), // synced itself
                TestLog.raw(id, 1, 4, 1001, 3, 1, effects), // before the last good record (time 1002)
                TestLog.raw(id, 1, 6, 5000, 3, 1, effects), // no room for 3, 4 and 5 before it
                TestLog.raw(id, 1, 4, 5000, 3, 0, effects), // no effect
                TestLog.raw(id, 2, 4, 5000, 3, 1, effects), // another type
                TestLog.raw(id, 1, 4, 5000, 3, 1, new byte[4]), // shorter than any record
                Arrays.copyOf(log, log.length))) { // the log so far
            byte[] bytes = interruptedWriteOf(log, TestLog.join(padding, record, padding), 30);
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
        RecordingDisk disk = new RecordingDisk(disk(interruptedWriteOf(log, value.array(), 30)));
        assertEquals(TestLog.records(20, 2), TestLog.start(disk, new LogSettings(1L << 30, 1 << 20)).records());
        long limit = 2L * value.capacity() + 12L * forgeries + (2 << 20); // the search, the last file's copy, two buffers
        assertTrue(disk.bytesRead() <= limit, disk.bytesRead() + " bytes read, at most " + limit + " expected");
        assertTrue(disk.bytesRead() >= value.capacity() + 12L * (forgeries - 10), "the forgeries were looked at");
    }

    // ---- rewriting the last file

    @Test
    void recordsThatNeverReachedTheDiskAreWrittenAgain() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        Started started = TestLog.start(disk, ONE_FILE);
        started.append(10_000, 2);
        started.writer().sync();
        started.append(10_000, 2);
        disk.failSyncs(1);
        assertThrows(IOException.class, started.writer()::sync);

        // Only the process restarts: 3 and 4 can be read, but they are in the system's memory only, and it thinks they are written.
        ForgetfulDisk restarted = disk.afterProcessCrash();
        Started second = TestLog.start(restarted, ONE_FILE);
        assertEquals(TestLog.records(10_000, 4), second.records());
        second.append(10_000, 1);
        second.writer().sync();

        // 5 was synced and acknowledged. It must not stand behind a hole.
        assertEquals(TestLog.records(10_000, 5), TestLog.start(restarted.afterPowerLoss(), ONE_FILE).records());
    }

    @Test
    void whatAnInterruptedRewriteLeftIsRemoved() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        TestLog.start(disk).append(20, 2);
        disk.put(LogFormat.temporaryName(FIRST), new byte[70]);
        disk.put("notes.tmp", new byte[7]); // not ours
        ForgetfulDisk next = disk.afterProcessCrash();
        next.usableBytes(64 + 2 * 65 - 70); // enough once the old copy is gone
        assertEquals(TestLog.records(20, 2), TestLog.start(next).records());
        assertEquals(List.of("notes.tmp", FIRST), next.list());
    }

    @Test
    void withoutRoomForTheCopyTheStartIsRefused() throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        TestLog.start(disk).append(20, 2);
        ForgetfulDisk full = disk.afterProcessCrash();
        full.usableBytes(100);
        RecordingDisk recording = new RecordingDisk(full);
        StartRefusedException refused = assertThrows(StartRefusedException.class, () -> TestLog.start(recording));
        assertTrue(refused.getMessage().contains("94 bytes are missing"), refused.getMessage());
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
        FailingDisk counting = new FailingDisk(new ForgetfulDisk(), 0, Fault.STOP);
        assertEquals(13, run(counting, new long[1]));
        for (Fault fault : List.of(Fault.STOP, Fault.STOP_HALF_WAY)) {
            for (int call = 1; call <= counting.calls(); call++) {
                String where = fault + " at call " + call;
                ForgetfulDisk disk = new ForgetfulDisk();
                FailingDisk stopping = new FailingDisk(disk, call, fault);
                long[] synced = {0};
                assertThrows(ProcessStopped.class, () -> run(stopping, synced), where);
                for (ForgetfulDisk next : List.of(disk.afterProcessCrash(), disk.afterPowerLoss())) {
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
        ForgetfulDisk before = new ForgetfulDisk();
        TestLog.start(before).append(400, 5);
        byte[] last = before.bytes(LogFormat.logName(5));
        before.put(LogFormat.logName(5), Arrays.copyOf(last, last.length - 1)); // seq 5 is torn
        before.put(LogFormat.temporaryName(LogFormat.logName(3)), new byte[20]);
        FailingDisk counting = new FailingDisk(before.afterProcessCrash(), 0, Fault.STOP);
        TestLog.start(counting);
        assertTrue(counting.calls() >= 6, "calls: " + counting.calls());
        for (int call = 1; call <= counting.calls(); call++) {
            ForgetfulDisk disk = before.afterProcessCrash();
            FailingDisk stopping = new FailingDisk(disk, call, Fault.STOP_HALF_WAY);
            assertThrows(ProcessStopped.class, () -> TestLog.start(stopping));
            for (ForgetfulDisk next : List.of(disk.afterProcessCrash(), disk.afterPowerLoss())) {
                assertEquals(TestLog.records(400, 4), TestLog.start(next).records(), "stopped at call " + call);
            }
        }
    }
}
