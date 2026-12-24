package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.FailingDisk;
import io.github.garima24112000.strata.storage.FailingDisk.Fault;
import io.github.garima24112000.strata.storage.ForgetfulDisk;
import io.github.garima24112000.strata.storage.RecordingDisk;
import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.StartRefusedException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** The log as a commit stage at the level {@code always} (ADR-004, sections 4, 5 and 9): the contract, and its own rules. */
class LogStageTest extends CommitStageContract {
    private final Map<CommitStage, LogOnTestDisk> logs = new IdentityHashMap<>();

    @Override
    CommitStage newStage() {
        LogOnTestDisk log = create();
        logs.put(log.log.stage(), log);
        return log.log.stage();
    }

    private static LogOnTestDisk create() {
        try {
            return LogOnTestDisk.create();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    void hold(CommitStage stage) {
        logs.get(stage).hold();
    }

    @Override
    void releaseAll(CommitStage stage) {
        logs.get(stage).release();
    }

    private static CommitRecord put(long seq, int valueBytes) {
        return new CommitRecord(seq, seq, List.of(new Effect.Put(Cmd.key("k" + seq), new byte[valueBytes], Expiry.NONE)), 1);
    }

    /** At every report the machine loses its power: what was reported must be on the disk. */
    @Test
    void underAlwaysNothingIsReportedBeforeItsSync() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        List<String> lost = new ArrayList<>();
        List<Long> reports = new ArrayList<>();
        log.log.stage().start(new CommitListener() {
            @Override
            public void committedThrough(long seq) { // on the log's thread, so the disk stands still
                reports.add(seq);
                try {
                    long kept = LogKit.recover(log.disk.afterPowerLoss()).state().lastSeq();
                    if (kept < seq) {
                        lost.add(seq + " was reported, but only " + kept + " would survive");
                    }
                } catch (IOException e) {
                    lost.add(e.toString());
                }
            }

            @Override
            public void failedFrom(long seq, Throwable cause) {
                lost.add("failed from " + seq + ": " + cause);
            }
        });
        for (long seq = 1; seq <= 50; seq++) {
            log.log.stage().submit(put(seq, 100));
        }
        log.log.stage().close();
        assertEquals(List.of(), lost);
        assertEquals(50, reports.getLast());
    }

    @Test
    void whatArrivesDuringASyncIsOneBatch() throws Exception {
        ForgetfulDisk disk = new ForgetfulDisk();
        List<RecordingDisk> calls = new ArrayList<>();
        LogOnTestDisk log = new LogOnTestDisk(disk, LogKit.ONE_FILE, LogOnTestDisk.NO_LIMIT, below -> {
            calls.add(new RecordingDisk(below));
            return calls.getFirst();
        });
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(21);
        log.log.stage().start(recorder);
        long before = forces(calls.getFirst());
        log.hold();
        log.log.stage().submit(put(1, 10));
        log.awaitHeld();
        for (long seq = 2; seq <= 21; seq++) {
            log.log.stage().submit(put(seq, 10));
        }
        assertEquals(List.of(), recorder.reports, "nothing is reported while the sync runs");
        log.release();
        recorder.awaitCommitted(21);
        log.log.stage().close();
        assertEquals(List.of("committed 1", "committed 21"), recorder.reports);
        assertEquals(before + 2, forces(calls.getFirst()), "one sync for each batch");
        assertEquals(List.of(), recorder.problems());
    }

    private static long forces(RecordingDisk disk) {
        return disk.calls().stream().filter(call -> call.kind() == Kind.FORCE).count();
    }

    /** Batches end at 4 MiB, and a record above that is a batch of its own. */
    @Test
    void aLargeRecordIsABatchOfItsOwn() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        Recorder recorder = new Recorder();
        recorder.highestSubmitted.set(6);
        log.log.stage().start(recorder);
        log.hold();
        log.log.stage().submit(put(1, 10));
        log.awaitHeld();
        int[] sizes = {10, 6 << 20, 3 << 20, 1000, 2 << 20};
        for (int i = 0; i < sizes.length; i++) {
            log.log.stage().submit(put(i + 2, sizes[i]));
        }
        log.release();
        log.log.stage().close();
        assertEquals(List.of("committed 1", "committed 2", "committed 3", "committed 5", "committed 6"), recorder.reports);
        DurableLog next = LogKit.recover(log.disk.afterPowerLoss());
        assertEquals(6, next.state().lastSeq());
        assertEquals(6 << 20, next.state().store().find(Cmd.key("k3")).value().length);
    }

    /** Planted W18. */
    @Test
    void aShortWriteIsCompleted() throws Exception {
        List<CommitRecord> records = new ArrayList<>();
        for (long seq = 1; seq <= 12; seq++) {
            records.add(put(seq, seq == 6 ? 5000 : 300)); // new files, and a record larger than the buffer
        }
        Map<String, String> expected = LogKit.content(LogKit.apply(records));
        for (int call = 1; call <= 40; call++) {
            int shortAt = call;
            LogOnTestDisk log = new LogOnTestDisk(new ForgetfulDisk(), LogOnTestDisk.SMALL, LogOnTestDisk.NO_LIMIT,
                    below -> new FailingDisk(below, shortAt, Fault.SHORT_WRITE));
            LogKit.append(log, records);
            assertEquals(expected, LogKit.content(LogKit.recover(log.disk.afterProcessCrash()).state().store()),
                    "short write at call " + call);
        }
    }

    // ---- the limit of the log (ADR-004, section 9)

    @Test
    void atItsLimitTheLogFailsAndSaysWhichSettingItIs() throws Exception {
        long record = 45 + 1 + 4 + 2 + 8 + 4 + 100;
        long limit = LogKit.HEADER + 5 * record;
        LogOnTestDisk log = new LogOnTestDisk(new ForgetfulDisk(), LogKit.ONE_FILE, limit, UnaryOperator.identity());
        Recorder recorder = new Recorder();
        log.log.stage().start(recorder);
        for (long seq = 1; seq <= 5; seq++) {
            recorder.highestSubmitted.set(seq);
            log.log.stage().submit(put(seq, 100));
            recorder.awaitCommitted(seq);
            assertEquals(seq < 3 ? 0 : 1, log.warnings.size(), "a warning at half, once: " + log.warnings);
        }
        recorder.highestSubmitted.set(6);
        log.log.stage().submit(put(6, 100));
        log.log.stage().close();
        assertEquals(6, recorder.failedFrom);
        assertEquals(2, log.warnings.size());
        assertTrue(log.warnings.get(0).contains("half of its limit"), log.warnings.get(0));
        assertTrue(log.warnings.get(1).contains("--max-log-bytes") && log.warnings.get(1).contains("at seq 6"), log.warnings.get(1));

        // A restart does not help.
        LogOnTestDisk next = new LogOnTestDisk(log.disk.afterPowerLoss(), LogKit.ONE_FILE, limit, UnaryOperator.identity());
        assertEquals(5, next.log.state().lastSeq());
        Recorder again = new Recorder();
        again.lastCommitted = 5;
        next.log.stage().start(again);
        next.log.stage().submit(put(6, 100));
        next.log.stage().close();
        assertEquals(List.of("failed 6"), again.reports);
    }

    // ---- the directory's lock

    @Test
    void theDirectoryStaysLockedUntilTheStageIsClosed() throws Exception {
        for (boolean started : List.of(false, true)) {
            LogOnTestDisk log = LogOnTestDisk.create();
            if (started) {
                log.log.stage().start(new Recorder());
            }
            assertThrows(StartRefusedException.class, log.disk::lock);
            log.log.stage().close();
            log.disk.lock();
        }
    }

    @Test
    void theNextRecordMustFollowTheRecoveredOnes() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        LogKit.append(log, List.of(put(1, 1), put(2, 1)));
        LogOnTestDisk next = log.restart(true);
        assertThrows(IllegalArgumentException.class, () -> next.log.stage().submit(put(1, 1)));
        assertThrows(IllegalArgumentException.class, () -> next.log.stage().submit(put(4, 1)));
        LogKit.append(next, List.of(put(3, 1)));
        assertEquals(3, next.restart(true).log.records());
    }
}
