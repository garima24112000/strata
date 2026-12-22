package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.llen;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** ADR-010, section 2: what pending writes to a large list cost, counted in bytes allocated, not time. */
class ListCostTest {
    private static final int LENGTH = 1_000_000;
    private static final int WRITES = 1_000;
    private static final long LIMIT = 4_000_000;

    /** Bytes allocated so far by the executor's thread. */
    private static long allocated(Harness h) {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        return h.view(v -> threads.getThreadAllocatedBytes(Thread.currentThread().threadId()));
    }

    /** Planted T6: one copy of the list's references alone is 4 MB. */
    @Test
    void aPendingPushCopiesNothing() {
        try (Harness h = new Harness()) {
            byte[] element = Cmd.bytes("element");
            byte[][] many = new byte[LENGTH][];
            java.util.Arrays.fill(many, element);
            Client c = h.client();
            c.send(new Command.Push(key("l"), false, many));
            h.view(StoreView::lastAssigned);
            h.stage.releaseAll();
            h.view(StoreView::commitPoint);
            long before = allocated(h);
            for (int i = 0; i < WRITES; i++) {
                c.send(i % 2 == 0 ? rpush("l", "x") : lpush("l", "y"));
            }
            long pushed = allocated(h) - before;
            assertEquals(WRITES + 1, h.lastAssigned());
            System.out.println("aPendingPushCopiesNothing: " + pushed + " bytes for " + WRITES + " pending pushes to a list of " + LENGTH);
            assertTrue(pushed < LIMIT, WRITES + " pending pushes allocated " + pushed + " bytes (limit " + LIMIT + ")");
            before = allocated(h);
            for (int i = 0; i < WRITES; i++) {
                c.send(i % 2 == 0 ? rpop("l") : lpop("l"));
            }
            long popped = allocated(h) - before;
            assertTrue(popped < LIMIT, WRITES + " pending pops allocated " + popped + " bytes (limit " + LIMIT + ")");
            before = allocated(h);
            h.stage.releaseAll();
            h.view(StoreView::commitPoint);
            long committed = allocated(h) - before;
            assertTrue(committed < LIMIT, "committing them allocated " + committed + " bytes (limit " + LIMIT + ")");
            c.send(llen("l"));
            h.view(StoreView::commitPoint);
            assertEquals(integer(LENGTH), c.results().getLast());
        }
    }
}
