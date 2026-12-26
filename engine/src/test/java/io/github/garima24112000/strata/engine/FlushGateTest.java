package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The gate that stops the writes when too many memtables wait to be written, and the limit of the disk (ADR-011, sections 1 and 9). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FlushGateTest {
    private static final Command[] WRITES = {Cmd.set("a", "1"), Cmd.set("b", "2"), Cmd.set("a", "3"), Cmd.set("c", "4"), Cmd.set("d", "5")};
    private static final Command LAST = Cmd.set("e", "6");

    /** Two memtables wait, and the third is full. */
    private static void closeTheGate(LogOnTestDisk log, Harness h) throws InterruptedException {
        log.gate.hold(Kind.FORCE, "table-");
        FlushKit.run(h, WRITES[0], WRITES[1], WRITES[2]);
        h.sync();
        assertEquals(2, log.info().frozenMemtables());
        assertFalse(log.isGateClosed(), "nothing waits yet");
    }

    /** Planted M24. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void writesWaitWhileTooManyMemtablesWait(LogLevel level) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH_WITH_GATE);
        try (Harness h = FlushKit.start(log, Harness.START)) {
            closeTheGate(log, h);
            long bytes = log.info().logBytes();
            Client c = h.client();
            c.send(WRITES[3], WRITES[4]);
            FlushKit.await("the log waits, or has written", () -> log.isGateClosed() || !c.replies().isEmpty());
            assertEquals(List.of(), c.replies(), "no write passes the closed gate");
            assertEquals(3, h.commitPoint());
            assertEquals(3, log.restart(false).log.state().lastSeq(), "and none is in the log");

            Client reader = h.client();
            reader.send(Cmd.get("a"), Cmd.get("b"));
            assertEquals(List.of(Cmd.bulk("3"), Cmd.bulk("2")), Cmd.results(reader.awaitReplies(2, Harness.LIMIT)), "reads go on");
            assertEquals(bytes, log.info().logBytes());
            assertFalse(log.info().flushStalled());
            assertEquals(List.of(), log.warnings);

            log.advance(Duration.ofSeconds(1)); // at everysec the sync of the last write is due now, and not only when it is 2 s old
            FlushKit.await("the sync", () -> log.info().durableSeq() == 3);
            log.advance(Duration.ofSeconds(1));
            FlushKit.await("the warning", () -> !log.warnings.isEmpty());
            assertTrue(log.warnings.getFirst().startsWith("the flushes are not keeping up: writes have waited for 2000 ms"), log.warnings::toString);
            assertTrue(log.info().flushStalled());
            assertFalse(log.info().stalled(), "the log's own disk is fine");
            log.advance(Duration.ofSeconds(5));
            assertEquals(List.of(), c.replies());

            log.gate.release();
            c.awaitReplies(2, Harness.LIMIT);
            FlushKit.await("the end of the warning", () -> log.warnings.size() == 2);
            assertEquals("the flushes have caught up; writes waited for at most 7000 ms", log.warnings.getLast());
            assertFalse(log.info().flushStalled());
            FlushKit.awaitInstalled(log);
            FlushKit.run(h, LAST); // a memtable that was full while two waited is frozen with the next write
            FlushKit.awaitInstalled(log);
            assertEquals(6, FlushKit.checkpoint(log));
            assertEquals(6, log.info().checkpointSeq());
            assertEquals(FlushKit.listed(log).size(), log.info().tables());
            assertEquals(0, log.info().frozenMemtables());
            assertEquals(List.of(), h.fatals);
        }
        assertEquals(FlushKit.statesAfter(WRITES[0], WRITES[1], WRITES[2], WRITES[3], WRITES[4], LAST).getLast(), FlushKit.content(log.restart(true)));
    }

    /** One installed memtable is enough. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void theGateOpensWhenOneIsInstalled(LogLevel level) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH_WITH_GATE);
        try (Harness h = FlushKit.start(log, Harness.START)) {
            closeTheGate(log, h);
            Client c = h.client();
            c.send(WRITES[3]);
            FlushKit.await("the log waits", log::isGateClosed);
            log.gate.hold(Kind.FORCE, "table-0000000000000000002");
            log.gate.release(Kind.FORCE, "table-");
            c.awaitReplies(1, Harness.LIMIT);
            assertEquals(1, FlushKit.checkpoint(log));
            log.gate.release();
        }
    }

    /** The first flush fails while writes wait at the gate: they are told so. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void aFailureEndsTheWait(LogLevel level) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH_WITH_GATE);
        try (Harness h = FlushKit.start(log, Harness.START)) {
            closeTheGate(log, h);
            Client c = h.client();
            c.send(WRITES[3], WRITES[4]);
            FlushKit.await("the log waits", log::isGateClosed);
            log.gate.failNext(Kind.FORCE, "table-");
            log.gate.release();
            assertEquals(List.of(Cmd.uncertainWrite(4), Cmd.uncertainWrite(4)), Cmd.results(c.awaitReplies(2, Harness.LIMIT)));
        }
        assertEquals(FlushKit.statesAfter(WRITES).get(3), FlushKit.content(log.restart(true)), "they were never written");
    }

    /**
     * Many writes through every gate at once: memtables of one or two records, a small B, and syncs that come only when they are asked
     * for, because the log's clock stands still. A thread that waits for one that waits for it would end this at the time limit.
     */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void theGatesNeverWaitForEachOther(LogLevel level) throws Exception {
        LogOnTestDisk log = new LogOnTestDisk(new PowerLossDisk(), LogOnTestDisk.SMALL,
                LogLimits.of(level, LogOnTestDisk.NO_LIMIT).withMaxUnsyncedBytes(250),
                new MemtableLimits(MemtableCharge.PER_KEY + 100, Long.MAX_VALUE), UnaryOperator.identity());
        List<Command> writes = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            writes.add(i % 7 == 0 ? Cmd.set("k" + i % 5, "v".repeat(400)) : Cmd.incr("n" + i % 3)); // some are larger than B
        }
        try (Harness h = FlushKit.start(log, Harness.START)) {
            Client c = h.client();
            for (int sent = 0; sent < writes.size(); sent += 3) { // each three fill a memtable, and it is frozen in the next three at the latest
                c.send(writes.subList(sent, sent + 3).toArray(Command[]::new));
                c.awaitReplies(sent + 3, Harness.LIMIT);
            }
            assertEquals(List.of(), h.fatals);
        }
        assertEquals(List.of(), log.warnings);
        LogOnTestDisk next = log.restart(true);
        assertTrue(next.info().tables() > 40, () -> "tables: " + next.info().tables());
        assertEquals(FlushKit.statesAfter(writes.toArray(Command[]::new)).getLast(), FlushKit.content(next));
    }

    // ---- the limit of the disk

    /** The same key again and again: the log stays short, and the tables fill the disk. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void logAndTablesTogetherReachTheLimit(LogLevel level) throws Exception {
        long limit = 12_000;
        LogOnTestDisk log = limited(new PowerLossDisk(), level, limit);
        long f;
        long half = 0;
        try (Harness h = FlushKit.start(log, Harness.START)) {
            Client c = h.client();
            for (int i = 1; ; i++) {
                long before = log.info().logBytes() + log.info().tableBytes();
                c.send(Cmd.set("k", "v".repeat(300) + i));
                Result reply = c.awaitReplies(i, Harness.LIMIT).getLast().result();
                if (reply instanceof Result.Err) {
                    assertEquals(Cmd.uncertainWrite(i), reply);
                    f = i;
                    break;
                }
                FlushKit.awaitInstalled(log);
                LogInfo info = log.info();
                assertTrue(info.logBytes() < limit / 4, "the log alone is far from the limit: " + info);
                assertTrue(info.logBytes() + info.tableBytes() <= limit + 500, "at most the last table is above it: " + info);
                if (half == 0 && !log.warnings.isEmpty()) {
                    half = before;
                }
            }
            c.send(Cmd.set("k", "x"), Cmd.get("k"));
            assertEquals(List.of(Cmd.readOnly(f), Cmd.bulk("v".repeat(300) + (f - 1))), Cmd.results(c.awaitReplies((int) f + 2, Harness.LIMIT)).subList((int) f, (int) f + 2));
        }
        List<String> expected = new ArrayList<>(List.of("half of its limit of 12000 bytes (--max-disk-bytes)", "above the limit of 12000 (--max-disk-bytes)"));
        if (level == LogLevel.EVERYSEC) {
            expected.add("everything acknowledged before the failure is synced");
        }
        assertEquals(expected.size(), log.warnings.size(), log.warnings::toString);
        for (int i = 0; i < expected.size(); i++) {
            assertTrue(log.warnings.get(i).contains(expected.get(i)), log.warnings::toString);
        }
        assertTrue(half > limit / 2 - 700 && half <= limit / 2 + 700, "the warning came at " + half);

        LogOnTestDisk again = limited(log.disk.afterPowerLoss(), level, limit);
        Map<String, String> content = FlushKit.content(again);
        assertEquals(f - 1, again.log.state().lastSeq());
        try (Harness h = FlushKit.start(again, Harness.START)) {
            Client c = h.client();
            c.send(Cmd.set("k", "x"));
            c.awaitReplies(1, Harness.LIMIT);
            c.send(Cmd.set("k", "y"));
            assertEquals(List.of(Cmd.uncertainWrite(f), Cmd.readOnly(f)), Cmd.results(c.awaitReplies(2, Harness.LIMIT)), "a restart does not help");
        }
        LogOnTestDisk higher = limited(again.disk.afterPowerLoss(), level, 2 * limit);
        assertEquals(content, FlushKit.content(higher));
        try (Harness h = FlushKit.start(higher, Harness.START)) {
            FlushKit.run(h, Cmd.set("k", "x"));
            assertEquals(0, h.failurePoint(), "a higher limit does");
        }
    }

    // ---- a restart at the limit, with a log that no table holds yet

    private static final MemtableLimits OF_2000_BYTES = new MemtableLimits(Long.MAX_VALUE, 2_000);
    private static final long LIMIT = 5_000;

    /** No table is finished, so the log alone reaches the limit. Returns F: the disk then holds the writes before it. */
    private static long fillWithLog(LogOnTestDisk log) throws Exception {
        log.gate.hold(Kind.FORCE, "table-");
        try (Harness h = FlushKit.start(log, Harness.START)) {
            Client c = h.client();
            for (int i = 1; ; i++) {
                c.send(Cmd.set("k", "v".repeat(300) + i));
                if (c.awaitReplies(i, Harness.LIMIT).getLast().result() instanceof Result.Err) {
                    log.gate.release();
                    return i;
                }
            }
        }
    }

    private static LogOnTestDisk restarted(LogOnTestDisk log, LogLevel level, boolean holdTables) throws Exception {
        return new LogOnTestDisk(log.disk.afterPowerLoss(), LogOnTestDisk.SMALL, LogLimits.of(level, LIMIT), OF_2000_BYTES, disk -> {
            if (holdTables) {
                ((GatedDisk) disk).hold(Kind.FORCE, "table-");
            }
            return disk;
        });
    }

    private static LogOnTestDisk atTheLimit(LogLevel level) throws Exception {
        return new LogOnTestDisk(new PowerLossDisk(), LogOnTestDisk.SMALL, LogLimits.of(level, LIMIT), OF_2000_BYTES, UnaryOperator.identity());
    }

    /** ADR-011, section 9: the start writes the replayed memtable into a table and deletes the log files, so there is room again. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void aRestartAtTheLimitCanMakeRoom(LogLevel level) throws Exception {
        LogOnTestDisk full = atTheLimit(level);
        long f = fillWithLog(full);
        LogOnTestDisk log = restarted(full, level, false);
        assertEquals(f - 1, log.log.state().lastSeq());
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.awaitInstalled(log);
            LogInfo info = log.info();
            assertEquals(f - 1, info.checkpointSeq());
            assertTrue(info.logBytes() + info.tableBytes() < LIMIT / 2, "there is room again: " + info);
            FlushKit.run(h, Cmd.set("k", "new"));
            assertEquals(0, h.failurePoint(), "the write is accepted");
            assertEquals(f, h.commitPoint());
        }
        LogOnTestDisk last = restarted(log, level, false);
        assertEquals(FlushKit.statesAfter(Cmd.set("k", "new")).getLast(), FlushKit.content(last));
    }

    /** A write that comes before the log files are deleted fails, and that stops the flush: the next start is at the same place. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void aWriteTooEarlyAfterARestartAtTheLimitFails(LogLevel level) throws Exception {
        LogOnTestDisk log = atTheLimit(level);
        long f = fillWithLog(log);
        for (int start = 1; start <= 3; start++) {
            log = restarted(log, level, true);
            assertEquals(f - 1, log.log.state().lastSeq(), "start " + start);
            assertEquals(0, log.log.checkpoint(), "start " + start);
            try (Harness h = FlushKit.start(log, Harness.START)) {
                Client c = h.client();
                c.send(Cmd.set("k", "v".repeat(300) + f)); // as long as the one that did not fit before
                c.awaitReplies(1, Harness.LIMIT);
                c.send(Cmd.set("k", "y"));
                assertEquals(List.of(Cmd.uncertainWrite(f), Cmd.readOnly(f)), Cmd.results(c.awaitReplies(2, Harness.LIMIT)), "start " + start);
                log.gate.release();
                log.flusher().await(Flusher::isStopped);
            }
            assertEquals(0, FlushKit.checkpoint(log), "start " + start + ": nothing was installed");
        }
    }

    private static LogOnTestDisk limited(PowerLossDisk disk, LogLevel level, long limit) throws Exception {
        return new LogOnTestDisk(disk, LogOnTestDisk.SMALL, LogLimits.of(level, limit), FlushKit.EACH_WITH_GATE, UnaryOperator.identity());
    }
}
