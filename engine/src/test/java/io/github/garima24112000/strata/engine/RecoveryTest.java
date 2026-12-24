package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.ForgetfulDisk;
import io.github.garima24112000.strata.storage.LogRecord;
import io.github.garima24112000.strata.storage.LogWriter;
import io.github.garima24112000.strata.storage.RecordOutput;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Recovery of the engine's state from the log (ADR-004, section 8). Storage's test of this name covers the files. */
class RecoveryTest {

    /** Every kind of effect, in forms that depend on earlier records: generations, indexes, headers alone. */
    private static List<CommitRecord> everyKind() {
        List<CommitRecord> records = LogKit.records(
                Cmd.set("s", "v1"), Cmd.setPx("t", "timed", 50), Cmd.expire("s", 100), Cmd.persist("s"), Cmd.incr("n"),
                Cmd.incrby("n", 41), Cmd.mset("a", "1", "b", "2", "a", "3"), Cmd.rpush("l", "x", "y", "z"), Cmd.lpush("l", "w"),
                Cmd.rpop("l"), Cmd.expire("l", 100), Cmd.persist("l"), Cmd.lpop("l"), Cmd.hset("h", "f", "1", "g", "2"),
                Cmd.hset("h", "f", "3"), Cmd.hdel("h", "g"), Cmd.expire("h", 100), Cmd.del("a", "b"), Cmd.rpush("a", "now a list"),
                Cmd.del("l"), Cmd.rpush("l", "again"), Cmd.set("", ""));
        assertEquals(22, records.size(), "every command wrote");
        return records;
    }

    @Test
    void everyKindOfWriteIsThereAfterARestart() throws Exception {
        List<CommitRecord> records = everyKind();
        DurableLog log = LogKit.recover(LogKit.disk(records));
        assertEquals(LogKit.content(LogKit.apply(records)), LogKit.content(log.state().store()));
        assertEquals(22, log.state().lastSeq());
        assertEquals(22, log.records());
        assertEquals(records.getLast().time(), log.state().lastTime());
    }

    /** Planted W3. One MSET is one record: its keys are all there or none is. */
    @Test
    void aLogCutAnywhereInsideAnMsetLeavesNoneOfIt() throws Exception {
        List<CommitRecord> before = LogKit.records(Cmd.mset("a", "old", "x", "1"));
        List<CommitRecord> all = LogKit.records(Cmd.mset("a", "old", "x", "1"), Cmd.mset("a", "new", "b", "2", "c", "3"));
        ForgetfulDisk whole = LogKit.disk(all);
        String name = LogKit.firstFile(whole);
        byte[] bytes = whole.bytes(name);
        int start = LogKit.disk(before).bytes(name).length;
        Map<String, String> without = LogKit.content(LogKit.apply(before));
        for (int length = start; length <= bytes.length; length++) {
            ForgetfulDisk cut = new ForgetfulDisk();
            cut.put(name, Arrays.copyOf(bytes, length));
            assertEquals(length == bytes.length ? LogKit.content(LogKit.apply(all)) : without,
                    LogKit.content(LogKit.recover(cut).state().store()), "cut to " + length + " of " + bytes.length + " bytes");
        }
        assertTrue(bytes.length - start > 60, "the second MSET was in the cut part");
    }

    /**
     * Planted W7. The store may already hold a part of the log, or all of it (from Section 8 on), and entries that had
     * expired may be gone from it. A record it has must not bring them back.
     */
    @Test
    void replayOverAStoreThatHasTheRecordsChangesNothing() throws Exception {
        List<CommitRecord> records = everyKind();
        ForgetfulDisk disk = LogKit.disk(records);
        for (int has = 0; has <= records.size(); has++) {
            CommittedStore store = LogKit.apply(records.subList(0, has));
            boolean removed = has >= 2;
            if (removed) {
                store.removeExpired(Cmd.key("t"));
            }
            long time = has == 0 ? 0 : records.get(has - 1).time();
            DurableLog log = LogKit.recover(disk.afterProcessCrash(), new StartState(store, has, time));
            Map<String, String> expected = LogKit.content(LogKit.apply(records));
            if (removed) {
                assertNotNull(expected.remove("t"));
            }
            assertEquals(expected, LogKit.content(log.state().store()), "the store had " + has + " records");
            assertEquals(records.size(), log.state().lastSeq());
        }
    }

    @Test
    void aLogThatEndsBeforeTheStoreDoesIsRefused() throws Exception {
        List<CommitRecord> records = everyKind();
        ForgetfulDisk disk = LogKit.disk(records.subList(0, 5));
        StartState later = new StartState(LogKit.apply(records), 22, records.getLast().time());
        assertThrows(StartRefusedException.class, () -> LogKit.recover(disk, later));
        disk.lock(); // the refused start gave the directory back
    }

    /** The executor continues from what was recovered; and so on, several times. */
    @Test
    void theServerGoesOnAfterEachRestart() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        for (int run = 1; run <= 6; run++) {
            try (Harness h = new Harness(log.log.stage(), Harness.settings(ManualClock.frozenAt(Harness.START)), log.log.state())) {
                Client c = h.client();
                c.send(Cmd.incr("runs"), Cmd.rpush("list", "run" + run), Cmd.hset("hash", "f" + run, "x"), Cmd.lrange("list", 0, -1));
                List<Reply> replies = c.awaitReplies(4, Harness.LIMIT);
                assertEquals(Cmd.integer(run), replies.get(0).result());
                assertEquals(run * 3L, replies.get(2).seq(), "seqs go on without a gap");
                assertEquals(run, ((Result.Array) replies.get(3).result()).size());
                assertEquals(List.of(), h.fatals);
            }
            Map<String, String> content = LogKit.content(log.log.state().store()); // the executor has stopped
            log = log.restart(run % 2 == 0);
            assertEquals(content, LogKit.content(log.log.state().store()), "after run " + run);
        }
    }

    // ---- records that are intact and still make no sense

    private static ForgetfulDisk with(int count, byte... effects) throws IOException {
        ForgetfulDisk disk = new ForgetfulDisk();
        try (LogWriter writer = WriteAheadLog.open(disk, LogKit.ONE_FILE, (seq, time, n, in) -> { }).writer()) {
            writer.append(new LogRecord() {
                @Override
                public long seq() {
                    return 1;
                }

                @Override
                public long time() {
                    return 1;
                }

                @Override
                public int count() {
                    return count;
                }

                @Override
                public int effectBytes() {
                    return effects.length;
                }

                @Override
                public void writeEffects(RecordOutput out) throws IOException {
                    out.putBytes(effects);
                }
            });
            writer.flush();
            writer.sync();
        }
        return disk.afterProcessCrash();
    }

    private static void assertRefused(String reason, ForgetfulDisk disk) {
        String name = LogKit.firstFile(disk);
        byte[] before = disk.bytes(name);
        String message = assertThrows(StartRefusedException.class, () -> LogKit.recover(disk)).getMessage();
        assertTrue(message.contains("seq 1") && message.contains(reason), message);
        assertTrue(Arrays.equals(before, disk.bytes(name)), "nothing was changed");
    }

    @Test
    void aRecordThatCannotBeUnderstoodStopsTheStart() throws Exception {
        assertRefused("unknown kind 6", with(1, (byte) 6, (byte) 0, (byte) 0, (byte) 0, (byte) 0));
        assertRefused("unknown kind 0", with(1, new byte[5]));
        byte[] delete = {2, 0, 0, 0, 0}; // of the empty key
        assertRefused("left over", with(1, Arrays.copyOf(delete, 6)));
        assertRefused("ends too early", with(2, delete));
        assertRefused("parts", with(1, (byte) 2, (byte) 0x7f, (byte) 0x7f, (byte) 0x7f, (byte) 0x7f));
        assertNull(LogKit.recover(with(1, delete)).state().store().find(Cmd.key("")));
    }

    @Test
    void aRecordThatNeedsAnEntryThatIsNotThereStopsTheStart() throws Exception {
        assertRefused("does not fit", with(1, (byte) 3, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0,
                (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 9)); // Expire of an absent key
    }
}
