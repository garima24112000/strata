package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bytes;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * What every {@link CommittedStore} does (ADR-010, section 9). Each implementation has a subclass;
 * Section 8 adds one for memtables.
 */
abstract class CommittedStoreContract {

    abstract CommittedStore newStore();

    static CommitRecord record(long seq, Effect... effects) {
        long bytes = 0;
        for (Effect e : effects) {
            bytes += e.stagedBytes();
        }
        return new CommitRecord(seq, seq, List.of(effects), bytes);
    }

    static Effect put(String key, String value, long at) {
        return new Effect.Put(key(key), bytes(value), at);
    }

    /** Everything in the store as text, after checking its own bookkeeping. */
    static Map<String, String> contents(CommittedStore store) {
        assertEquals("", store.check());
        Map<String, String> all = new TreeMap<>();
        store.forEach((k, f) -> all.put(k.toString(), show(f)));
        assertEquals(all.size(), store.size());
        all.forEach((k, text) -> assertEquals(text, show(store.find(key(k))), "find and forEach agree on " + k));
        return all;
    }

    private static String show(CommittedStore.Found f) {
        return Cmd.text(f.value()) + (f.at() == Expiry.NONE ? "" : "@" + f.at());
    }

    /** Applies the record, then applies it again and checks that nothing changed. */
    static void applyTwice(CommittedStore store, CommitRecord record) {
        store.apply(record);
        Map<String, String> once = contents(store);
        int volatileOnce = store.volatileCount();
        store.apply(record);
        assertEquals(once, contents(store), "applying seq " + record.seq() + " a second time changed the store");
        assertEquals(volatileOnce, store.volatileCount());
    }

    @Test
    void aRecordsEffectsAreAllApplied() {
        CommittedStore store = newStore();
        assertNull(store.find(key("a")));
        store.apply(record(1, put("a", "1", Expiry.NONE), put("b", "2", 50)));
        assertEquals(Map.of("a", "1", "b", "2@50"), contents(store));
        store.apply(record(2, new Effect.Delete(key("a")), new Effect.Expire(key("b"), Expiry.NONE), put("c", "3", Expiry.NONE)));
        assertEquals(Map.of("b", "2", "c", "3"), contents(store));
    }

    @Test
    void applyingARecordASecondTimeChangesNothing() {
        CommittedStore store = newStore();
        applyTwice(store, record(1, put("a", "1", 10), put("b", "2", Expiry.NONE)));
        applyTwice(store, record(2, new Effect.Expire(key("a"), 99)));
        applyTwice(store, record(3, new Effect.Expire(key("a"), Expiry.NONE)));
        applyTwice(store, record(4, new Effect.Delete(key("b"))));
        assertEquals(Map.of("a", "1"), contents(store));
    }

    /** ADR-009, E-1: a store has no clock, so an entry whose expiry has passed is stored and found. */
    @Test
    void expiredEntriesStayUntilRemoved() {
        CommittedStore store = newStore();
        store.apply(record(1_000_000, put("k", "v", 5)));
        assertEquals(Map.of("k", "v@5"), contents(store));
        store.removeExpired(key("k"));
        assertNull(store.find(key("k")));
        assertEquals(0, store.volatileCount());
        assertEquals(Map.of(), contents(store));
    }

    @Test
    void anExpireWithoutAnEntryIsRefused() {
        CommittedStore store = newStore();
        assertThrows(IllegalStateException.class, () -> store.apply(record(1, new Effect.Expire(key("k"), 1000))));
    }

    @Test
    void samplingReachesEveryKeyWithAnExpiryAndNoOther() {
        CommittedStore store = newStore();
        for (int i = 0; i < 20; i++) {
            store.apply(record(i + 1, put("k" + i, "v", i % 2 == 0 ? 100 + i : Expiry.NONE)));
        }
        assertEquals(10, store.volatileCount());
        SplittableRandom random = new SplittableRandom(7);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 2_000; i++) {
            CommittedStore.VolatileKey v = store.sample(random);
            assertEquals(store.find(v.key()).at(), v.at());
            assertTrue(v.at() != Expiry.NONE);
            seen.add(v.key().toString());
        }
        assertEquals(10, seen.size(), seen.toString());
    }
}
