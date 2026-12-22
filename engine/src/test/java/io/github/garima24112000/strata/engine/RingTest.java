package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The array ring against a plain list, across growth, shrinking and wrap-around. */
class RingTest {

    @Test
    void agreesWithAPlainList() {
        long seed = new Random().nextLong();
        Random random = new Random(seed);
        Ring<Integer> ring = new Ring<>();
        List<Integer> model = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            // Phases of growth and of shrinking, so that capacity goes up and down.
            boolean growing = (i / 2_000) % 2 == 0;
            if (random.nextInt(10) < (growing ? 7 : 3)) {
                if (random.nextBoolean()) {
                    ring.addFirst(i);
                    model.add(0, i);
                } else {
                    ring.addLast(i);
                    model.add(i);
                }
            } else {
                int n = Math.min(model.size(), random.nextInt(4));
                if (random.nextBoolean()) {
                    ring.removeFirst(n);
                    model.subList(0, n).clear();
                } else {
                    ring.removeLast(n);
                    model.subList(model.size() - n, model.size()).clear();
                }
            }
            if (!model.isEmpty() && random.nextInt(5) == 0) {
                int at = random.nextInt(model.size());
                ring.set(at, -i);
                model.set(at, -i);
            }
            assertEquals(model.size(), ring.size(), "seed " + seed);
            int from = random.nextInt(model.size() + 1);
            int n = random.nextInt(model.size() - from + 1);
            Object[] out = new Object[n + 2];
            ring.copy(from, n, out, 1);
            assertEquals(null, out[0]);
            assertEquals(null, out[n + 1]);
            for (int k = 0; k < n; k++) {
                assertEquals(model.get(from + k), out[1 + k], "seed " + seed + ", step " + i);
            }
            if (!model.isEmpty()) {
                assertEquals(model.get(0), ring.first());
                assertEquals(model.get(model.size() - 1), ring.last());
            }
        }
    }

    @Test
    void capacityFollowsTheSizeBothWays() {
        Ring<byte[]> ring = new Ring<>(1_000);
        assertEquals(1_024, ring.capacity());
        for (int i = 0; i < 1_025; i++) {
            ring.addLast(new byte[0]);
        }
        assertEquals(2_048, ring.capacity());
        ring.removeFirst(1_025 - 512);
        assertEquals(1_024, ring.capacity(), "a quarter full: halved");
        ring.removeLast(511);
        assertTrue(ring.capacity() <= 4, "one element left: " + ring.capacity());
    }

    @Test
    void outOfRangeIsRefused() {
        Ring<Integer> ring = new Ring<>();
        ring.addLast(1);
        assertThrows(IndexOutOfBoundsException.class, () -> ring.get(1));
        assertThrows(IndexOutOfBoundsException.class, () -> ring.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> ring.removeFirst(2));
        assertThrows(IndexOutOfBoundsException.class, () -> ring.copy(0, 2, new Object[2], 0));
        Object[] none = {};
        ring.copy(1, 0, none, 0);
        assertArrayEquals(new Object[0], none);
    }
}
