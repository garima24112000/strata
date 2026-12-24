package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Expiry across a restart (ADR-009, section 12; ADR-004, section 8). */
class RecoveryExpiryTest {
    private static Harness start(LogOnTestDisk log, long clock) {
        return new Harness(log.log.stage(), Harness.settings(ManualClock.frozenAt(clock)), log.log.state());
    }

    /** Planted W8. The clock is an hour earlier after the restart. */
    @Test
    void recordTimesNeverDecreaseAcrossRestart() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        try (Harness h = start(log, Harness.START)) {
            Client c = h.client();
            c.send(Cmd.set("a", "1"), Cmd.setPx("t", "x", 5_000));
            c.awaitReplies(2, Harness.LIMIT);
        }
        log = log.restart(true);
        try (Harness h = start(log, Harness.START - 3_600_000)) {
            Client c = h.client();
            c.send(Cmd.set("b", "2"), Cmd.pttl("t"));
            List<Reply> replies = c.awaitReplies(2, Harness.LIMIT);
            assertEquals(Harness.START, replies.get(0).time(), "the first new write's time is not before the last one's");
            assertEquals(List.of(Result.OK, Cmd.integer(5_000)), c.results());
        }
        List<Long> times = new ArrayList<>();
        WriteAheadLog.open(log.disk.afterPowerLoss(), LogOnTestDisk.SMALL, (seq, time, count, effects) -> times.add(time)).writer().close();
        assertEquals(List.of(Harness.START, Harness.START, Harness.START), times);
    }

    /** Planted W9. The next record may need the entry, and only the executor decides what has expired. */
    @Test
    void replayAppliesAnExpiredPut() throws Exception {
        List<CommitRecord> records = LogKit.records(Cmd.setPx("k", "v", 1));
        DurableLog log = LogKit.recover(LogKit.disk(records)); // the test's times are long past by any real clock
        assertNotNull(log.state().store().find(Cmd.key("k")), "the expired entry is in the store");
        try (Harness h = new Harness(log.stage(), Harness.settings(ManualClock.frozenAt(Harness.START + 2)), log.state())) {
            Client c = h.client();
            c.send(Cmd.get("k"));
            assertEquals(Result.NIL, c.awaitReplies(1, Harness.LIMIT).getFirst().result(), "and no client sees it");
        }
    }

    /**
     * ADR-009's crash timeline: a key with an expiry, a {@code PERSIST} just before it, a crash, and a restart after the time
     * has passed. The key is there, for good.
     */
    @Test
    void persistAfterExpiryTimeSurvivesReplay() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        try (Harness h = start(log, Harness.START)) {
            Client c = h.client();
            c.send(Cmd.set("s", "v"), Cmd.rpush("l", "x", "y"), Cmd.hset("h", "f", "v"));
            for (String key : List.of("s", "l", "h")) {
                c.send(Cmd.pexpire(key, 100));
            }
            c.awaitReplies(6, Harness.LIMIT);
            h.clock.advance(99);
            c.send(Cmd.persist("s"), Cmd.persist("l"), Cmd.persist("h"));
            assertEquals(List.of(Cmd.integer(1), Cmd.integer(1), Cmd.integer(1)),
                    Cmd.results(c.awaitReplies(9, Harness.LIMIT)).subList(6, 9));
        }
        log = log.restart(true);
        try (Harness h = start(log, Harness.START + 1_000_000)) {
            Client c = h.client();
            c.send(Cmd.get("s"), Cmd.lrange("l", 0, -1), Cmd.hget("h", "f"), Cmd.ttl("s"), Cmd.ttl("l"), Cmd.ttl("h"));
            c.awaitReplies(6, Harness.LIMIT);
            assertEquals(List.of(Cmd.bulk("v"), Cmd.array("x", "y"), Cmd.bulk("v"), Cmd.integer(-1), Cmd.integer(-1), Cmd.integer(-1)),
                    c.results());
        }
    }
}
