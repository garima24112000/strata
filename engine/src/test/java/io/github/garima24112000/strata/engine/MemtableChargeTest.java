package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * A memtable holds no more heap than it is charged (ADR-011, section 1), also when it is the last one that holds its keys and values.
 * So the limits on charge are limits on memory. Here nothing else holds them: the records are dropped, and there is no in-memory map.
 */
class MemtableChargeTest {
    private static final int RECORDS = 100_000;

    @Test
    void stringsHoldAtMostTheirCharge() {
        check("string, distinct keys", RECORDS, i -> new Effect.Put(key(i), value(1), 5));
        check("string, 100-byte values", RECORDS, i -> new Effect.Put(key(i), value(100), 5));
        check("delete marker", RECORDS, i -> new Effect.Delete(key(i)));
    }

    /** Keys whose hashes are equal make the map use its larger tree nodes. A client can choose such keys. */
    @Test
    void keysWithEqualHashesHoldAtMostTheirCharge() {
        check("string, colliding keys", 1 << 16, i -> new Effect.Put(colliding(i), value(1), 5));
        check("hash, one key, colliding fields", 1 << 16, i -> field(Cmd.key("h"), 1, i + 1, colliding(i)));
    }

    @Test
    void listsHoldAtMostTheirCharge() {
        check("list, distinct keys, one element", RECORDS, i -> new Effect.ListWrite(key(i), new ListHeader(i + 1, 0, 1, 5), 0, values(1)));
        check("list, one key, one element at a time", RECORDS, i -> new Effect.ListWrite(Cmd.key("l"), new ListHeader(1, 0, i + 1, 5), i, values(1)));
        check("list, 1,000 elements in each push", 200, i -> new Effect.ListWrite(key(i), new ListHeader(i + 1, 0, 1_000, 5), 0, values(1_000)));
        check("list, only the header", RECORDS, i -> new Effect.ListWrite(key(i), new ListHeader(i + 1, 0, 1, 5)));
    }

    @Test
    void hashesHoldAtMostTheirCharge() {
        check("hash, distinct keys, one field", RECORDS, i -> field(key(i), i + 1, 1, key(i)));
        check("hash, one key, one field at a time", RECORDS, i -> field(Cmd.key("h"), 1, i + 1, key(i)));
        check("hash, removed fields", RECORDS, i -> new Effect.HashWrite(Cmd.key("h"), new HashHeader(1, 1, 5), Effect.HashWrite.NO_FIELDS,
                Effect.HashWrite.NO_VALUES, new Key[] {key(i)}));
        check("hash, only the header", RECORDS, i -> new Effect.HashWrite(key(i), new HashHeader(i + 1, 1, 5)));
    }

    private static Effect field(Key key, long generation, long count, Key name) {
        return new Effect.HashWrite(key, new HashHeader(generation, count, 5), new Key[] {name}, values(1), Effect.HashWrite.NO_FIELDS);
    }

    private static Key key(int i) {
        return Key.of(String.format(Locale.ROOT, "%09d", i).getBytes(StandardCharsets.US_ASCII)); // 9 bytes: the most padding
    }

    /** 16 pairs of bytes that each add the same to the hash. */
    private static Key colliding(int i) {
        byte[] bytes = new byte[32];
        for (int bit = 0; bit < 16; bit++) {
            boolean one = (i >> bit & 1) == 1;
            bytes[2 * bit] = (byte) (one ? 'B' : 'A');
            bytes[2 * bit + 1] = (byte) (one ? 'B' : 'a');
        }
        return Key.of(bytes);
    }

    private static byte[] value(int length) {
        return new byte[length];
    }

    private static byte[][] values(int count) {
        byte[][] values = new byte[count][];
        Arrays.setAll(values, i -> value(1));
        return values;
    }

    private static void check(String what, int records, IntFunction<Effect> effect) {
        CommittedStore unused = new CommittedState(); // only an EXPIRE of a string reads it
        List<Memtable> held = new ArrayList<>();
        long before = liveHeap();
        Memtable memtable = new Memtable(1);
        held.add(memtable);
        for (int i = 0; i < records; i++) {
            memtable.apply(new CommitRecord(i + 1, 1, List.of(effect.apply(i)), 1), unused);
        }
        long heap = liveHeap() - before;
        System.out.printf(Locale.ROOT, "MemtableChargeTest: %s: %d bytes of heap for each record, charged %d; headroom %.0f%%%n", what,
                heap / records, memtable.charge() / records, 100.0 * (memtable.charge() - heap) / heap);
        assertTrue(heap > records * 40L, "the measurement saw the memtable: " + heap + " bytes");
        assertTrue(heap <= memtable.charge(), what + ": " + heap + " bytes of heap, but charged " + memtable.charge());
        assertEquals(1, held.size());
    }

    private static long liveHeap() {
        Runtime r = Runtime.getRuntime();
        System.gc();
        return r.totalMemory() - r.freeMemory();
    }
}
