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
        String what = f.list() != null ? f.list().toString() : f.hash() != null ? f.hash().toString() : Cmd.text(f.value());
        return what + (f.at() == Expiry.NONE ? "" : "@" + f.at());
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

    // ---- lists (ADR-010, section 1)

    static Effect list(String key, long generation, long head, long tail, long at, long first, String... elements) {
        return new Effect.ListWrite(key(key), new ListHeader(generation, head, tail, at), first, Cmd.elements(elements));
    }

    /** The list's elements, read by its header; also checks a read of every part of it. */
    static List<String> elements(CommittedStore store, String key) {
        ListHeader h = store.find(key(key)).list();
        int n = (int) h.length();
        byte[][] all = new byte[n][];
        store.range(key(key), h.generation(), h.head(), h.tail(), all, 0);
        for (int from = 0; from < n; from++) {
            byte[][] part = new byte[n + 1][];
            store.range(key(key), h.generation(), h.head() + from, h.tail(), part, 1);
            for (int i = from; i < n; i++) {
                assertEquals(Cmd.text(all[i]), Cmd.text(part[1 + i - from]));
            }
        }
        return java.util.Arrays.stream(all).map(Cmd::text).toList();
    }

    @Test
    void listWritesChangeOnlyWhatTheyNameAndMayBeAppliedTwice() {
        CommittedStore store = newStore();
        applyTwice(store, record(1, list("l", 1, 0, 3, Expiry.NONE, 0, "a", "b", "c")));
        applyTwice(store, record(2, list("l", 1, -2, 3, Expiry.NONE, -2, "y", "z")));
        assertEquals(List.of("y", "z", "a", "b", "c"), elements(store, "l"));
        applyTwice(store, record(3, list("l", 1, -1, 2, 500, 0))); // one popped at each end, and an expiry
        assertEquals(List.of("z", "a", "b"), elements(store, "l"));
        assertEquals(500, store.find(key("l")).at());
        assertEquals(1, store.volatileCount());
        applyTwice(store, record(4, list("l", 1, -1, 3, 500, 2, "d")));
        assertEquals(List.of("z", "a", "b", "d"), elements(store, "l"));
        applyTwice(store, record(5, list("l", 1, -1, 3, Expiry.NONE, 0)));
        assertEquals(0, store.volatileCount());
        applyTwice(store, record(6, new Effect.Delete(key("l"))));
        assertNull(store.find(key("l")));
    }

    /** L-6: an index popped and pushed again holds the newer element. */
    @Test
    void aReusedIndexHoldsTheNewestElement() {
        CommittedStore store = newStore();
        store.apply(record(1, list("l", 1, 0, 2, Expiry.NONE, 0, "a", "b")));
        for (int i = 2; i < 40; i += 4) {
            applyTwice(store, record(i, list("l", 1, 1, 2, Expiry.NONE, 1)));
            applyTwice(store, record(i + 1, list("l", 1, 0, 2, Expiry.NONE, 0, "a" + i)));
            applyTwice(store, record(i + 2, list("l", 1, 0, 1, Expiry.NONE, 0)));
            applyTwice(store, record(i + 3, list("l", 1, 0, 2, Expiry.NONE, 1, "b" + i)));
            assertEquals(List.of("a" + i, "b" + i), elements(store, "l"));
        }
    }

    /** A list created again has a new generation, and shows nothing of the old one. */
    @Test
    void aNewGenerationReplacesTheEntryWhateverItsType() {
        CommittedStore store = newStore();
        store.apply(record(1, list("l", 1, 0, 2, 900, 0, "a", "b")));
        applyTwice(store, record(2, list("l", 2, -1, 0, Expiry.NONE, -1, "x")));
        assertEquals(List.of("x"), elements(store, "l"));
        assertEquals(0, store.volatileCount());
        applyTwice(store, record(3, put("l", "s", 700)));
        assertEquals(Map.of("l", "s@700"), contents(store));
        applyTwice(store, record(4, list("l", 4, 0, 1, Expiry.NONE, 0, "y")));
        assertEquals(List.of("y"), elements(store, "l"));
        assertEquals(0, store.volatileCount());
    }

    /** L-5, and headers and elements that do not fit together: bugs, never applied silently. */
    @Test
    void aListWriteThatDoesNotFitIsRefused() {
        CommittedStore store = newStore();
        assertThrows(IllegalStateException.class, () -> store.apply(record(5, list("absent", 1, 0, 1, Expiry.NONE, 0))));
        store.apply(record(6, put("s", "v", Expiry.NONE)));
        assertThrows(IllegalStateException.class, () -> store.apply(record(7, list("s", 1, 0, 1, Expiry.NONE, 0))));
        store.apply(record(8, list("l", 8, 0, 2, Expiry.NONE, 0, "a", "b")));
        assertThrows(IllegalStateException.class, () -> store.apply(record(9, list("l", 7, 0, 3, Expiry.NONE, 2, "c"))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(9, new Effect.Expire(key("l"), 10))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(9, list("l", 8, 0, 4, Expiry.NONE, 3, "d"))), "a hole");
        assertThrows(IllegalStateException.class, () -> store.range(key("l"), 7, 0, 1, new byte[1][], 0));
        assertThrows(IllegalStateException.class, () -> store.range(key("l"), 8, 0, 9, new byte[9][], 0));
        assertThrows(IllegalArgumentException.class, () -> new ListHeader(8, 3, 3, Expiry.NONE), "a list is never empty (L-4)");
    }

    // ---- hashes (ADR-010, section 1)

    /** {@code sets}: alternating fields and values. */
    static Effect hash(String key, long generation, long count, long at, String[] sets, String... removed) {
        Command.HashSet s = sets.length == 0 ? null : (Command.HashSet) Cmd.hset(key, sets);
        return new Effect.HashWrite(key(key), new HashHeader(generation, count, at), s == null ? new Key[0] : s.fields(),
                s == null ? new byte[0][] : s.values(), java.util.Arrays.stream(removed).map(Cmd::key).toArray(Key[]::new));
    }

    static String[] sets(String... fieldsAndValues) {
        return fieldsAndValues;
    }

    /** The hash's fields, read all at once; also checks a read of each one. */
    static Map<String, String> fields(CommittedStore store, String key) {
        HashHeader h = store.find(key(key)).hash();
        Map<String, String> all = new TreeMap<>();
        store.fields(key(key), h.generation(), (f, v) -> assertNull(all.put(f.toString(), Cmd.text(v)), f + " twice"));
        assertEquals(h.count(), all.size(), "the header's count (L-3)");
        all.forEach((f, v) -> assertEquals(v, Cmd.text(store.field(key(key), h.generation(), key(f)))));
        assertNull(store.field(key(key), h.generation(), key("no such field")));
        return all;
    }

    @Test
    void hashWritesChangeOnlyTheFieldsTheyNameAndMayBeAppliedTwice() {
        CommittedStore store = newStore();
        applyTwice(store, record(1, hash("h", 1, 2, Expiry.NONE, sets("f", "1", "g", "2"))));
        applyTwice(store, record(2, hash("h", 1, 3, Expiry.NONE, sets("f", "9", "i", "3"))));
        assertEquals(Map.of("f", "9", "g", "2", "i", "3"), fields(store, "h"));
        applyTwice(store, record(3, hash("h", 1, 2, 500, sets(), "g")));
        assertEquals(Map.of("f", "9", "i", "3"), fields(store, "h"));
        assertEquals(500, store.find(key("h")).at());
        assertEquals(1, store.volatileCount());
        applyTwice(store, record(4, hash("h", 1, 2, 500, sets("g", "again"), "f")));
        assertEquals(Map.of("g", "again", "i", "3"), fields(store, "h"));
        applyTwice(store, record(5, hash("h", 1, 2, Expiry.NONE, sets())));
        assertEquals(0, store.volatileCount());
        assertEquals(Map.of("g", "again", "i", "3"), fields(store, "h"));
        applyTwice(store, record(6, new Effect.Delete(key("h"))));
        assertNull(store.find(key("h")));
    }

    /** A hash created again has a new generation, and shows nothing of the old one, whatever the type. */
    @Test
    void aNewHashGenerationReplacesTheEntry() {
        CommittedStore store = newStore();
        store.apply(record(1, hash("k", 1, 2, 900, sets("a", "1", "b", "2"))));
        applyTwice(store, record(2, hash("k", 2, 1, Expiry.NONE, sets("c", "3"))));
        assertEquals(Map.of("c", "3"), fields(store, "k"));
        assertEquals(0, store.volatileCount());
        applyTwice(store, record(3, list("k", 3, 0, 1, Expiry.NONE, 0, "x")));
        assertEquals(List.of("x"), elements(store, "k"));
        applyTwice(store, record(4, hash("k", 4, 1, 700, sets("d", "4"))));
        assertEquals(Map.of("d", "4"), fields(store, "k"));
        assertEquals(1, store.volatileCount());
        applyTwice(store, record(5, put("k", "s", Expiry.NONE)));
        assertEquals(Map.of("k", "s"), contents(store));
    }

    /** L-3 and L-5: writes that do not fit the stored hash are bugs, never applied silently. */
    @Test
    void aHashWriteThatDoesNotFitIsRefused() {
        CommittedStore store = newStore();
        assertThrows(IllegalStateException.class, () -> store.apply(record(5, hash("absent", 1, 1, Expiry.NONE, sets()))));
        store.apply(record(6, put("s", "v", Expiry.NONE)));
        assertThrows(IllegalStateException.class, () -> store.apply(record(7, hash("s", 1, 1, Expiry.NONE, sets("f", "v")))));
        store.apply(record(8, list("l", 8, 0, 1, Expiry.NONE, 0, "a")));
        assertThrows(IllegalStateException.class, () -> store.apply(record(9, hash("l", 8, 1, Expiry.NONE, sets("f", "v")))));
        store.apply(record(10, hash("h", 10, 1, Expiry.NONE, sets("f", "v"))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(11, hash("h", 9, 2, Expiry.NONE, sets("g", "v")))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(11, new Effect.Expire(key("h"), 10))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(11, list("h", 10, 0, 1, Expiry.NONE, 0, "a"))));
        assertThrows(IllegalStateException.class, () -> store.apply(record(11, hash("h", 10, 5, Expiry.NONE, sets("g", "v")))), "count");
        assertThrows(IllegalStateException.class, () -> store.field(key("h"), 9, key("f")));
        assertThrows(IllegalStateException.class, () -> store.fields(key("h"), 9, (f, v) -> { }));
        assertThrows(IllegalStateException.class, () -> store.field(key("l"), 8, key("f")));
        assertThrows(IllegalArgumentException.class, () -> new HashHeader(8, 0, Expiry.NONE), "a hash is never empty (L-4)");
    }
}
