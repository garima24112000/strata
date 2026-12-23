package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 5: LRANGE's indexes, as observed on redis-server 8.12.2. */
class ListRangeTest {

    private record Row(long start, long stop, String... expected) {
    }

    private static final List<Row> ROWS = List.of(
            new Row(0, -1, "a", "b", "c", "d", "e"), new Row(0, 0, "a"), new Row(0, 4, "a", "b", "c", "d", "e"),
            new Row(-1, -1, "e"), new Row(4, 4, "e"), new Row(1, 3, "b", "c", "d"), new Row(-4, -2, "b", "c", "d"),
            new Row(-2, -1, "d", "e"), new Row(-100, 1, "a", "b"), new Row(3, 100, "d", "e"),
            new Row(5, 10), new Row(3, 1), new Row(-100, -50), new Row(0, -6), new Row(-1, -2),
            new Row(Long.MIN_VALUE, Long.MAX_VALUE, "a", "b", "c", "d", "e"), new Row(Long.MAX_VALUE, Long.MIN_VALUE),
            new Row(Long.MIN_VALUE, Long.MIN_VALUE), new Row(Long.MAX_VALUE, Long.MAX_VALUE));

    /** The same rows on a committed list, and on one whose parts are committed, pending, popped and pushed again. */
    @Test
    void indexesMatchRedis() {
        try (Harness h = new Harness()) {
            Client setup = h.client();
            setup.send(rpush("committed", "a", "b", "c", "d", "e"), rpush("mixed", "x", "c", "y", "y"));
            h.sync();
            h.stage.releaseAll();
            setup.send(rpop("mixed", 2), lpop("mixed"), lpush("mixed", "b", "a"), rpush("mixed", "d"), rpush("mixed", "e"));
            h.sync();
            for (String list : List.of("committed", "mixed")) {
                Client c = h.client();
                for (Row r : ROWS) {
                    c.send(lrange(list, r.start(), r.stop()));
                }
                h.sync();
                if (list.equals("mixed")) {
                    assertEquals(List.of(), c.results(), "a read of a pending list waits");
                    h.stage.releaseAll();
                    h.sync();
                }
                for (int i = 0; i < ROWS.size(); i++) {
                    Row r = ROWS.get(i);
                    assertEquals(array(r.expected()), c.results().get(i), list + ": LRANGE " + r.start() + " " + r.stop());
                }
            }
        }
    }

    /** Every pair of ends on lists of 0 to 6 elements, against the rule written out index by index. */
    @Test
    void everyPairOfEndsOnShortLists() throws InterruptedException {
        try (Harness h = new Harness(new ImmediateCommitStage())) {
            Client c = h.client();
            List<Result> expected = new ArrayList<>();
            for (int n = 0; n <= 6; n++) {
                if (n > 0) {
                    c.send(rpush("l" + n, java.util.stream.IntStream.range(0, n).mapToObj(Integer::toString).toArray(String[]::new)));
                    expected.add(integer(n));
                }
                for (int start = -8; start <= 8; start++) {
                    for (int stop = -8; stop <= 8; stop++) {
                        c.send(lrange("l" + n, start, stop));
                        List<String> in = new ArrayList<>();
                        for (int i = 0; i < n; i++) {
                            if (i >= (start < 0 ? start + n : start) && i <= (stop < 0 ? stop + n : stop)) {
                                in.add(Integer.toString(i));
                            }
                        }
                        expected.add(array(in.toArray(String[]::new)));
                    }
                }
            }
            c.awaitReplies(expected.size(), Harness.LIMIT);
            assertEquals(expected, c.results());
        }
    }
}
