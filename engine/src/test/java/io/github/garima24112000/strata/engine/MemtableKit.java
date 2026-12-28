package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** Reads memtables as a start would read the tables written from them (ADR-011, section 7, step 4), and compares them with the in-memory map. */
final class MemtableKit {
    static final MemtableLimits NEVER_FULL = new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE);

    private MemtableKit() {
    }

    static Harness harness(MemtableLimits limits) {
        return new Harness(ControllableCommitStage.paused(),
                Harness.settings(ManualClock.frozenAt(Harness.START)), StartState.empty().withMemtables(limits));
    }

    static <T> T memtables(Harness h, Function<Memtables, T> task) {
        try {
            return h.executor.callWithMemtables((v, m) -> task.apply(m)).get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new AssertionError("the task on the memtables failed", e);
        }
    }

    static long number(Harness h, ToLongFunction<Memtables> of) {
        return MemtableKit.<Long>memtables(h, of::applyAsLong);
    }

    static boolean is(Harness h, Predicate<Memtables> condition) {
        return MemtableKit.<Boolean>memtables(h, condition::test);
    }

    static void freeze(Harness h) {
        memtables(h, m -> {
            m.freeze(Harness.START);
            return null;
        });
    }

    /**
     * The memtables together must hold exactly the in-memory map, and every entry the seq and the very arrays of the record it came
     * from. An entry that is only in the memtables must have expired: active expiry removes it from the map alone.
     */
    static void check(Harness h) {
        List<CommitRecord> records = h.submitted();
        try {
            h.executor.callWithMemtables((v, m) -> {
                List<Memtable> all = newestFirst(m);
                checkRanges(all, v.commitPoint());
                all.forEach(memtable -> checkSources(memtable, records));
                Map<String, String> expected = new TreeMap<>();
                v.committedEntries().forEach((key, entry) -> expected.put(key.toString(), text(entry)));
                Map<String, String> merged = new TreeMap<>();
                merge(all).forEach((key, entry) -> {
                    if (Expiry.live(entry.at(), v.now()) || expected.containsKey(key.toString())) {
                        merged.put(key.toString(), text(entry));
                    }
                });
                assertEquals(expected, merged, "the memtables merged differ from the in-memory map");
                return null;
            }).get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof AssertionError failed) {
                throw failed;
            }
            throw new AssertionError(e.getCause());
        } catch (InterruptedException | java.util.concurrent.TimeoutException e) {
            throw new AssertionError(e);
        }
    }

    static List<Memtable> newestFirst(Memtables m) {
        List<Memtable> all = new ArrayList<>();
        all.add(m.active());
        m.frozen().descendingIterator().forEachRemaining(all::add);
        return all;
    }

    /** The ranges join from 1 to C: every committed record is in exactly one memtable, and no other is. */
    private static void checkRanges(List<Memtable> newestFirst, long commitPoint) {
        long end = commitPoint;
        for (Memtable m : newestFirst) {
            assertEquals(end, m.lastSeq(), "a memtable's last seq");
            end = m.firstSeq() - 1;
        }
        assertEquals(0, end, "the first memtable begins at seq 1");
    }

    /** The first entry found for a key decides. For a list or a hash, older memtables add what is missing of that generation. */
    static Map<Key, StoreView.Entry> merge(List<Memtable> newestFirst) {
        Map<Key, StoreView.Entry> result = new TreeMap<>();
        List<Key> seen = new ArrayList<>();
        for (int i = 0; i < newestFirst.size(); i++) {
            List<Memtable> fromHere = newestFirst.subList(i, newestFirst.size());
            newestFirst.get(i).entries().forEach((key, entry) -> {
                if (seen.contains(key)) {
                    return;
                }
                seen.add(key);
                switch (entry) {
                    case Memtable.DeletedEntry d -> { }
                    case Memtable.StringEntry s -> result.put(key, new StoreView.Entry(s.value(), null, null, s.at()));
                    case Memtable.ListEntry l -> result.put(key, new StoreView.Entry(null, list(key, l.header(), fromHere), null, l.header().at()));
                    case Memtable.HashEntry h -> result.put(key, new StoreView.Entry(null, null, hash(key, h.header(), fromHere), h.header().at()));
                }
            });
        }
        return result;
    }

    private static StoreView.ListEntry list(Key key, ListHeader header, List<Memtable> newestFirst) {
        byte[][] elements = new byte[Math.toIntExact(header.length())][];
        long[] seqs = new long[elements.length];
        for (Memtable m : newestFirst) {
            if (m.entries().get(key) instanceof Memtable.ListEntry e && e.header().generation() == header.generation()) {
                for (Memtable.Run run = e.newest(); run != null; run = run.older()) {
                    for (int i = 0; i < run.elements().length; i++) {
                        long index = run.first() + i;
                        if (index >= header.head() && index < header.tail()) {
                            int at = Math.toIntExact(index - header.head());
                            if (run.seq() > seqs[at]) { // L-6: the highest seq, wherever it is found
                                seqs[at] = run.seq();
                                elements[at] = run.elements()[i];
                            }
                        }
                    }
                }
            }
        }
        List<byte[]> all = new ArrayList<>();
        for (int i = 0; i < elements.length; i++) {
            assertNotNull(elements[i], "a hole in the list " + key + " at index " + (header.head() + i));
            all.add(elements[i]);
        }
        return new StoreView.ListEntry(header.generation(), header.head(), all);
    }

    private static StoreView.HashEntry hash(Key key, HashHeader header, List<Memtable> newestFirst) {
        Map<Key, Memtable.Field> states = new TreeMap<>();
        for (Memtable m : newestFirst) {
            if (m.entries().get(key) instanceof Memtable.HashEntry e && e.header().generation() == header.generation()) {
                e.fields().forEach(states::putIfAbsent);
            }
        }
        Map<Key, byte[]> fields = new TreeMap<>();
        states.forEach((field, state) -> {
            if (state.value() != null) {
                fields.put(field, state.value());
            }
        });
        assertEquals(header.count(), fields.size(), () -> "the fields of the hash " + key + " are " + fields.keySet() + ", its header counts");
        return new StoreView.HashEntry(header.generation(), fields);
    }

    /** Every seq is that of the record that wrote the entry, and the arrays are the record's own: shared, not copied. */
    private static void checkSources(Memtable m, List<CommitRecord> records) {
        m.entries().forEach((key, entry) -> {
            Effect last = effect(m, records, entry.seq(), key);
            switch (entry) {
                case Memtable.DeletedEntry d -> assertTrue(last instanceof Effect.Delete, () -> last + " for a delete marker");
                case Memtable.StringEntry s -> {
                    if (last instanceof Effect.Put p) {
                        assertSame(p.value(), s.value());
                        assertEquals(p.at(), s.at());
                    } else {
                        assertEquals(((Effect.Expire) last).at(), s.at());
                    }
                }
                case Memtable.ListEntry l -> {
                    assertEquals(((Effect.ListWrite) last).header(), l.header());
                    long before = Long.MAX_VALUE;
                    for (Memtable.Run run = l.newest(); run != null; run = run.older()) {
                        assertTrue(run.seq() < before, "the runs go from the newest to the oldest, one for each push");
                        before = run.seq();
                        Effect.ListWrite push = (Effect.ListWrite) effect(m, records, run.seq(), key);
                        assertSame(push.elements(), run.elements());
                        assertEquals(push.first(), run.first());
                    }
                }
                case Memtable.HashEntry h -> {
                    assertEquals(((Effect.HashWrite) last).header(), h.header());
                    h.fields().forEach((name, field) -> {
                        Effect.HashWrite write = (Effect.HashWrite) effect(m, records, field.seq(), key);
                        if (field.value() == null) {
                            assertTrue(List.of(write.removed()).contains(name));
                        } else {
                            assertSame(write.values()[List.of(write.fields()).indexOf(name)], field.value());
                        }
                    });
                }
            }
        });
    }

    private static Effect effect(Memtable m, List<CommitRecord> records, long seq, Key key) {
        assertTrue(seq >= m.firstSeq() && seq <= m.lastSeq(), () -> "seq " + seq + " in the memtable of " + m.firstSeq() + " to " + m.lastSeq());
        CommitRecord record = records.get(Math.toIntExact(seq - 1));
        assertEquals(seq, record.seq());
        return record.effects().stream().filter(e -> e.key().equals(key)).findFirst().orElseThrow();
    }

    private static String text(StoreView.Entry e) {
        StringBuilder text = new StringBuilder(e.at() == Expiry.NONE ? "" : "at " + e.at() + ": ");
        if (e.list() != null) {
            text.append("list ").append(e.list().generation()).append(" from ").append(e.list().head());
            e.list().elements().forEach(element -> text.append(' ').append(Key.of(element)));
        } else if (e.hash() != null) {
            text.append("hash ").append(e.hash().generation());
            new TreeMap<>(e.hash().fields()).forEach((field, value) -> text.append(' ').append(field).append('=').append(Key.of(value)));
        } else {
            text.append(Key.of(e.value()));
        }
        return text.toString();
    }
}
