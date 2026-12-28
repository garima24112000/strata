package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.TableFiles;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Expired entries in a flush, and the clock after a restart (ADR-009, section 3a; ADR-011, section 7, "The clock floor"). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FlushExpiryTest {
    private static final long T = Harness.START;

    /**
     * Planted M18, ADR-009's crash timeline. {@code PERSIST} was executed while the key was live. When the memtable with the key is frozen
     * the time is past its expiry, but the {@code PERSIST} is not in it, and needs the entry.
     */
    @Test
    void flushKeepsAnExpiredEntryAPendingRecordMayNeed() throws Exception {
        // Three records with a value fill a memtable; the three without one that follow stay in the next.
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(3 * MemtableCharge.PER_KEY, Long.MAX_VALUE));
        try (Harness h = FlushKit.start(log, T)) {
            Client c = h.client();
            log.hold();
            c.send(Cmd.setPx("s", "v", 5), Cmd.setPx("s2", "v", 5), Cmd.setPx("gone", "v", 1), Cmd.persist("s"), Cmd.persist("s2"));
            h.sync();
            h.clock.advance(10);
            c.send(Cmd.get("other"));
            h.sync();
            log.release();
            c.awaitReplies(6, Harness.LIMIT);
            assertEquals(Cmd.integer(1), c.results().get(3));
            FlushKit.awaitInstalled(log);
            assertEquals(3, FlushKit.checkpoint(log));
        }
        Map<String, String> before = FlushKit.content(log);
        for (boolean power : List.of(false, true)) {
            LogOnTestDisk found = log.restart(power); // PERSIST finds the entries, or this throws
            assertEquals("at " + Expiry.NONE + ": v", FlushKit.content(found).get("s"));
            assertEquals(before.get("s2"), FlushKit.content(found).get("s2"));
        }
    }

    /** Planted M19. The key's older version is in an older table and must not come back. The same for a list and a hash. */
    @Test
    void flushTombstonesAnExpiredEntryAboveAnOlderVersion() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(3 * MemtableCharge.PER_KEY, Long.MAX_VALUE));
        try (Harness h = FlushKit.start(log, T)) {
            FlushKit.run(h, Cmd.set("k", "old"), Cmd.set("l", "old"), Cmd.set("h", "old"));
            FlushKit.awaitInstalled(log);
            FlushKit.run(h, Cmd.setPx("k", "new", 5));
            h.clock.advance(10);
            FlushKit.run(h, Cmd.del("l"), Cmd.set("h", "new"));
            FlushKit.awaitInstalled(log);
            assertEquals(List.of(3L, 6L), FlushKit.listed(log));
        }
        LogOnTestDisk found = log.restart(true);
        assertEquals(Map.of("h", "at " + Expiry.NONE + ": new"), FlushKit.content(found), "k and l stay gone");
    }

    @Test
    void anExpiredListOrHashIsDroppedWithItsElements() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
        try (Harness h = FlushKit.start(log, T)) {
            FlushKit.run(h, Cmd.rpush("l", "a", "b"), Cmd.hset("h", "f", "v"));
            Client c = h.client();
            log.hold();
            c.send(Cmd.pexpire("l", 5), Cmd.pexpire("h", 5));
            h.sync();
            h.clock.advance(10);
            c.send(Cmd.get("other"));
            h.sync();
            log.release();
            c.awaitReplies(3, Harness.LIMIT);
            FlushKit.awaitInstalled(log);
        }
        LogOnTestDisk found = log.restart(true);
        // The record behind the first PEXPIRE was executed before its expiry, so that list's header stays; nothing is behind the second.
        assertEquals(List.of("l"), List.copyOf(FlushKit.content(found).keySet()));
        try (Harness h = FlushKit.start(found, T - 1_000)) {
            Client c = h.client();
            c.send(Cmd.lrange("l", 0, -1), Cmd.hget("h", "f"));
            assertEquals(List.of(Cmd.array(), Result.NIL), Cmd.results(c.awaitReplies(2, Harness.LIMIT)), "no client sees either");
        }
    }

    /**
     * Planted M17, ADR-011's timeline. The last write expires, the memtable is frozen with the key dropped, and the clock is earlier after
     * the restart. By that clock the key would be live, but it is gone: so the time starts where it was gone for good.
     */
    @Test
    void aDroppedKeyStaysExpiredWhenTheClockGoesBack() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
        dropAnExpiredKey(log);
        assertEquals(Map.of(), FlushKit.content(log.restart(true)), "the table has a delete marker");
        TableFiles.Listed manifest = FlushKit.manifest(log);
        assertEquals(T, manifest.timeOfCheckpoint());
        assertEquals(T + 10, manifest.clockFloor(), "the time the expiry was compared with");
        LogOnTestDisk found = log.restart(true);
        try (Harness h = FlushKit.start(found, T + 3)) {
            Client c = h.client();
            c.send(Cmd.get("k"));
            Reply reply = c.awaitReplies(1, Harness.LIMIT).getFirst();
            assertEquals(Result.NIL, reply.result());
            assertTrue(reply.time() > T + 5, "at " + reply.time() + " the key would still be live");
        }
    }

    /** {@code SET k v PX 5} is the last write; its commit comes 10 ms later, when it has expired. */
    private static void dropAnExpiredKey(LogOnTestDisk log) throws Exception {
        try (Harness h = FlushKit.start(log, T)) {
            Client c = h.client();
            log.hold();
            c.send(Cmd.setPx("k", "v", 5));
            h.sync();
            h.clock.advance(10);
            c.send(Cmd.get("other"));
            h.sync();
            log.release();
            c.awaitReplies(2, Harness.LIMIT);
            FlushKit.awaitInstalled(log);
        }
    }

    /**
     * Planted M16. Every record is in a table, and the clock is an hour earlier after the restart. The first new write must not have a
     * lower time than any that a flush has relied on; and so on over several restarts with nothing new.
     */
    @Test
    void checkpointStoresTheHighestTime() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
        dropAnExpiredKey(log);
        for (int restart = 0; restart < 3; restart++) {
            log = log.restart(restart % 2 == 0);
            assertEquals(1, log.log.checkpoint(), "every record is in a table");
        }
        assertEquals(T + 10, log.log.state().lastTime());
        try (Harness h = FlushKit.start(log, T - 3_600_000)) {
            Client c = h.client();
            c.send(Cmd.set("b", "2"));
            assertEquals(T + 10, c.awaitReplies(1, Harness.LIMIT).getFirst().time());
        }
        assertEquals(T + 10, log.restart(true).log.state().lastTime());
    }
}
