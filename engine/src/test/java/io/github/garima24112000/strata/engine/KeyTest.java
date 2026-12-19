package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/** ADR-003, section 1a and invariant 14. */
class KeyTest {

    @Test
    void equalityHashAndOrderAreByContent() {
        Key a = Key.of(new byte[] {1, 2, 3});
        Key same = Key.of(new byte[] {1, 2, 3});
        Key longer = Key.of(new byte[] {1, 2, 3, 0});
        Key high = Key.of(new byte[] {(byte) 0xff});
        assertEquals(a, same);
        assertEquals(a.hashCode(), same.hashCode());
        assertEquals(0, a.compareTo(same));
        assertNotEquals(a, longer);
        assertTrue(a.compareTo(longer) < 0, "a prefix sorts first");
        assertTrue(a.compareTo(high) < 0, "bytes compare unsigned: 0xff is the largest");
        assertEquals("\\x01\\x02\\x03", a.toString());
    }

    @Test
    void theArrayIsNeverHandedOut() {
        byte[] bytes = {7, 8};
        Key k = Key.of(bytes);
        byte[] copy = k.toByteArray();
        assertNotSame(bytes, copy);
        copy[0] = 0;
        assertEquals(Key.of(new byte[] {7, 8}), k);
    }

    /**
     * 2^17 different keys with the same hash code: every key is a sequence of 17 two-byte blocks,
     * each "Aa" or "BB", which have the same Arrays.hashCode contribution. In one HashMap bucket they
     * form a tree only because Key is Comparable; as a list, inserting and finding them all would
     * take on the order of 10^10 comparisons.
     */
    @Test
    void collidingKeysDoNotDegradeTheMap() {
        int blocks = 17;
        int n = 1 << blocks;
        Key[] keys = new Key[n];
        for (int i = 0; i < n; i++) {
            byte[] b = new byte[2 * blocks];
            for (int j = 0; j < blocks; j++) {
                boolean upper = ((i >> j) & 1) == 1;
                b[2 * j] = (byte) (upper ? 'B' : 'A');
                b[2 * j + 1] = (byte) (upper ? 'B' : 'a');
            }
            keys[i] = Key.of(b);
        }
        assertEquals(keys[0].hashCode(), keys[n - 1].hashCode(), "the keys must collide");
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            Map<Key, Integer> map = new HashMap<>();
            for (int i = 0; i < n; i++) {
                map.put(keys[i], i);
            }
            for (int i = 0; i < n; i++) {
                assertEquals(i, map.get(keys[i]).intValue());
            }
            assertEquals(n, map.size());
        });
    }
}
