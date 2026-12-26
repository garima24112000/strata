package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The memtables beside the in-memory map (ADR-011, sections 1, 2 and 10). */
class MemtableTest {
    private static void commit(Harness h, Client c, Command... commands) {
        for (Command command : commands) {
            c.send(command);
            h.sync();
            h.clock.advance(1);
        }
        h.stage.releaseAll();
        h.sync();
    }

    private static Memtable.Entry active(Harness h, String key) {
        return MemtableKit.memtables(h, m -> m.active().entries().get(Cmd.key(key)));
    }

    private static List<Long> frozenEnds(Harness h) {
        return MemtableKit.memtables(h, m -> m.frozen().stream().map(Memtable::lastSeq).toList());
    }

    @Test
    void aRemovedFieldStaysRemovedAboveAnOlderTable() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.hset("h", "a", "1", "b", "2"));
            MemtableKit.freeze(h);
            commit(h, c, Cmd.hdel("h", "a"));
            MemtableKit.check(h);
            Memtable.HashEntry entry = assertInstanceOf(Memtable.HashEntry.class, active(h, "h"));
            assertEquals(Set.of(Cmd.key("a")), entry.fields().keySet(), "only what changed");
            assertNull(entry.fields().get(Cmd.key("a")).value());
        }
    }

    @Test
    void anExpiryOfAnOlderStringKeepsItsValue() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.set("k", "value"));
            MemtableKit.freeze(h);
            commit(h, c, Cmd.pexpire("k", 5_000));
            MemtableKit.check(h);
            Memtable.StringEntry entry = assertInstanceOf(Memtable.StringEntry.class, active(h, "k"));
            assertEquals(2, entry.seq());
            assertEquals(Harness.START + 1 + 5_000, entry.at());
            assertSame(((Effect.Put) h.submitted().getFirst().effects().getFirst()).value(), entry.value(), "shared, not copied");

            MemtableKit.freeze(h);
            commit(h, c, Cmd.persist("k"));
            MemtableKit.check(h);
            assertEquals(Expiry.NONE, ((Memtable.StringEntry) active(h, "k")).at());
        }
    }

    @Test
    void aWriteThatFailsNeverReachesAMemtable() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.set("k", "committed"), Cmd.rpush("l", "a"), Cmd.hset("h", "f", "1"));
            c.send(Cmd.set("k", "pending"), Cmd.set("new", "pending"), Cmd.rpush("l", "b"), Cmd.hset("h", "f", "2"), Cmd.del("k"));
            h.sync();
            assertEquals(8, h.lastAssigned());
            assertEquals(3, MemtableKit.number(h, m -> m.active().lastSeq()), "executed is not committed");
            MemtableKit.check(h);

            h.stage.releaseThrough(4); // the first of them commits, the others fail
            h.stage.failNow();
            h.sync();
            assertEquals(5, h.failurePoint());
            MemtableKit.check(h);
            assertEquals(4, MemtableKit.number(h, m -> m.active().lastSeq()));
            assertEquals(Set.of(Cmd.key("k"), Cmd.key("l"), Cmd.key("h")), MemtableKit.memtables(h, m -> Set.copyOf(m.active().entries().keySet())));
            assertArrayEquals(Cmd.bytes("pending"), ((Memtable.StringEntry) active(h, "k")).value());
            assertEquals(2, ((Memtable.ListEntry) active(h, "l")).newest().seq());
        }
    }

    @Test
    void aMemtableIsFrozenBehindAWholeRecord() {
        // One key is charged more than half the limit, so the record passes it in its middle.
        try (Harness h = MemtableKit.harness(new MemtableLimits(MemtableCharge.PER_KEY + 100, Long.MAX_VALUE))) {
            Client c = h.client();
            commit(h, c, Cmd.set("k", "v"));
            assertEquals(List.of(), frozenEnds(h));
            commit(h, c, Cmd.mset("a", "1", "b", "2", "c", "3"));
            assertEquals(List.of(2L), frozenEnds(h));
            assertEquals(Set.of(Cmd.key("k"), Cmd.key("a"), Cmd.key("b"), Cmd.key("c")),
                    MemtableKit.memtables(h, m -> Set.copyOf(m.frozen().getFirst().entries().keySet())));
            assertTrue(MemtableKit.is(h, m -> m.active().isEmpty()));
            MemtableKit.freeze(h);
            assertEquals(List.of(2L), frozenEnds(h), "an empty memtable is not frozen");
            MemtableKit.check(h);
        }
    }

    /** One key overwritten for ever is charged once, but its log grows. */
    @Test
    void aMemtableIsFrozenByItsLog() {
        CommitRecord record = new CommitRecord(1, 1, List.of(new Effect.Put(Cmd.key("k"), Cmd.bytes("v"), Expiry.NONE)), 1);
        long each = io.github.garima24112000.strata.storage.LogWriter.bytesOf(EffectCodec.toLog(record));
        try (Harness h = MemtableKit.harness(new MemtableLimits(Long.MAX_VALUE, 3 * each))) {
            Client c = h.client();
            for (int i = 0; i < 7; i++) {
                commit(h, c, Cmd.set("k", "v"));
            }
            assertEquals(List.of(3L, 6L), frozenEnds(h));
            assertEquals(MemtableCharge.PER_KEY + 2L, MemtableKit.number(h, m -> m.frozen().getFirst().charge()));
            assertEquals(3 * each, MemtableKit.number(h, m -> m.frozen().getFirst().logBytes()));
            assertEquals(each, MemtableKit.number(h, m -> m.active().logBytes()));
            MemtableKit.check(h);
        }
    }

    /** The bytes counted for the log are those the log writes. */
    @Test
    void theLogOfAMemtableHasTheSizeOfItsRecords() throws IOException {
        List<CommitRecord> records = LogKit.records(Cmd.set("k", "value"), Cmd.setPx("k", "v", 100), Cmd.pexpire("k", 50),
                Cmd.rpush("l", "a", "bcd"), Cmd.lpop("l"), Cmd.hset("h", "f", "1", "g", "2"), Cmd.hdel("h", "f"), Cmd.del("k", "l"));
        CommittedStore store = new CommittedState();
        Memtable memtable = new Memtable(1);
        for (CommitRecord r : records) {
            store.apply(r);
            memtable.apply(r, store);
        }
        var disk = LogKit.disk(records);
        assertEquals(disk.bytes(LogKit.firstFile(disk)).length - LogKit.HEADER, memtable.logBytes());
    }

    @Test
    void whatIsReplacedIsNoLongerCharged() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.hset("k", "f", "12345", "g", "1"));
            assertCharge(h, MemtableCharge.PER_COLLECTION + 2 * MemtableCharge.PER_FIELD + 2 + 6);
            commit(h, c, Cmd.hset("k", "f", "1"));
            assertCharge(h, MemtableCharge.PER_COLLECTION + 2 * MemtableCharge.PER_FIELD + 2 + 2);
            commit(h, c, Cmd.hdel("k", "f"));
            assertCharge(h, MemtableCharge.PER_COLLECTION + 2 * MemtableCharge.PER_FIELD + 2 + 1);
            commit(h, c, Cmd.set("k", "123"));
            assertCharge(h, 3);
            commit(h, c, Cmd.del("k"));
            assertCharge(h, 0);
            commit(h, c, Cmd.rpush("k", "12", "3"));
            assertCharge(h, MemtableCharge.PER_COLLECTION + MemtableCharge.PER_RUN + 2 * MemtableCharge.PER_ELEMENT + 3);
            commit(h, c, Cmd.lpop("k")); // the run stays as it is: its array holds both elements
            assertCharge(h, MemtableCharge.PER_COLLECTION + MemtableCharge.PER_RUN + 2 * MemtableCharge.PER_ELEMENT + 3);
            commit(h, c, Cmd.del("k"));
            assertCharge(h, 0);
        }
    }

    private static void assertCharge(Harness h, long besidesTheKey) {
        assertEquals(MemtableCharge.PER_KEY + 1 + besidesTheKey, MemtableKit.number(h, m -> m.active().charge()));
    }

    /** A push of many elements has one run with one seq. An index that is used again is in two runs. */
    @Test
    void aListHasOneRunForEachPush() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.rpush("l", "a", "b", "c"), Cmd.rpop("l"), Cmd.rpush("l", "d"));
            Memtable.Run newest = ((Memtable.ListEntry) active(h, "l")).newest();
            assertEquals(3, newest.seq());
            assertEquals(2, newest.first());
            assertEquals(1, newest.older().seq());
            assertEquals(3, newest.older().elements().length);
            assertNull(newest.older().older());
            MemtableKit.check(h);
        }
    }

    @Test
    void aNewListOrHashHidesTheOldOneInAnOlderTable() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.rpush("l", "a", "b"), Cmd.hset("h", "f", "1", "g", "2"));
            MemtableKit.freeze(h);
            commit(h, c, Cmd.del("l", "h"), Cmd.rpush("l", "c"), Cmd.hset("h", "f", "3"));
            MemtableKit.check(h);
            MemtableKit.freeze(h);
            commit(h, c, Cmd.pexpire("l", 1_000), Cmd.pexpire("h", 1_000)); // only the headers change
            MemtableKit.check(h);
            assertNull(((Memtable.ListEntry) active(h, "l")).newest());
            assertEquals(Set.of(), ((Memtable.HashEntry) active(h, "h")).fields().keySet());
        }
    }

    /** Active expiry takes a key out of the map only: the memtable's entry with its expiry hides older versions. */
    @Test
    void anExpiredKeyStaysInTheMemtable() {
        try (Harness h = MemtableKit.harness(MemtableKit.NEVER_FULL)) {
            Client c = h.client();
            commit(h, c, Cmd.set("k", "old"));
            MemtableKit.freeze(h);
            commit(h, c, Cmd.setPx("k", "new", 10));
            h.clock.advance(100);
            h.slices(1);
            assertEquals(0, h.committedSize());
            assertEquals(2, active(h, "k").seq());
            MemtableKit.check(h);
        }
    }

    @Test
    void thereAreNoMemtablesUnlessTheSettingsAskForThem() {
        try (Harness h = new Harness()) {
            commit(h, h.client(), Cmd.set("k", "v"));
            assertTrue(MemtableKit.is(h, m -> m == null));
        }
    }
}
