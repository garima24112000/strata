package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** ADR-010, section 2: what pending writes to a large hash cost, counted in bytes allocated, not time. */
class HashCostTest {
    private static final int FIELDS = 200_000;
    private static final int WRITES = 1_000;
    /** One copy of the hash's table alone is 1 MB, and its entries 6 MB more. */
    private static final long LIMIT = 4_000_000;

    private static long allocated(Harness h) {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        return h.view(v -> threads.getThreadAllocatedBytes(Thread.currentThread().threadId()));
    }

    /** Planted T23. */
    @Test
    void aPendingHsetCopiesNothing() {
        try (Harness h = new Harness()) {
            Key[] fields = new Key[FIELDS];
            byte[][] values = new byte[FIELDS][];
            for (int i = 0; i < FIELDS; i++) {
                fields[i] = key("field" + i);
                values[i] = Cmd.bytes("v");
            }
            Client c = h.client();
            c.send(new Command.HashSet(key("h"), fields, values));
            h.view(StoreView::lastAssigned);
            h.stage.releaseAll();
            h.view(StoreView::commitPoint);
            long before = allocated(h);
            for (int i = 0; i < WRITES; i++) {
                c.send(i % 2 == 0 ? hset("h", "field" + i, "x") : hdel("h", "field" + i));
            }
            long pending = allocated(h) - before;
            assertEquals(WRITES + 1, h.lastAssigned());
            System.out.println("aPendingHsetCopiesNothing: " + pending + " bytes for " + WRITES + " pending writes to a hash of " + FIELDS);
            assertTrue(pending < LIMIT, WRITES + " pending writes allocated " + pending + " bytes (limit " + LIMIT + ")");
            before = allocated(h);
            h.stage.releaseAll();
            h.view(StoreView::commitPoint);
            long committed = allocated(h) - before;
            assertTrue(committed < LIMIT, "committing them allocated " + committed + " bytes (limit " + LIMIT + ")");
            c.send(Cmd.hlen("h"));
            h.view(StoreView::commitPoint);
            assertEquals(Cmd.integer(FIELDS - WRITES / 2), c.results().getLast());
        }
    }
}
