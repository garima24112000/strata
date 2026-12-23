package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * ADR-010, "Index reuse" (L-6): an index popped and pushed again in the same generation holds two
 * elements, one of them often committed and the other pending. The newest wins.
 */
class ListIndexReuseTest {

    private static final int ROUNDS = 3_000;

    /**
     * Pops and pushes at the same indexes at both ends, with commits at random points in between, so
     * versions of one index are committed and pending at once. Every LRANGE equals the model
     * (planted T20). A new seed each run.
     */
    @Test
    void popAndPushAtTheSameIndexReadsTheNewest() {
        long seed = new Random().nextLong();
        Random random = new Random(seed);
        try (Harness h = new Harness()) {
            List<String> model = new ArrayList<>(List.of("a", "b", "c", "d", "e"));
            Client c = h.client();
            c.send(rpush("l", "a", "b", "c", "d", "e"));
            List<Result> expected = new ArrayList<>(List.of(integer(5)));
            long submitted = 1;
            int next = 0;
            int mixed = 0;
            for (int i = 0; i < ROUNDS; i++) {
                boolean left = random.nextBoolean();
                int n = 1 + random.nextInt(3); // two elements at least are never popped: one generation
                List<String> end = left ? model.subList(0, n) : model.subList(model.size() - n, model.size());
                List<String> popped = left ? List.copyOf(end) : List.copyOf(end.reversed());
                end.clear();
                c.send(left ? lpop("l", n) : rpop("l", n));
                expected.add(array(popped.toArray(String[]::new)));
                String[] pushed = new String[n];
                for (int k = 0; k < n; k++) {
                    pushed[k] = "n" + next++;
                    model.add(left ? 0 : model.size(), pushed[k]);
                }
                if (random.nextInt(4) == 0) {
                    h.stage.releaseThrough(submitted + random.nextInt(2)); // between the pop and the push
                }
                c.send(left ? lpush("l", pushed) : rpush("l", pushed));
                expected.add(integer(5));
                submitted += 2;
                c.send(lrange("l", 0, -1));
                expected.add(array(model.toArray(String[]::new)));
                int from = random.nextInt(5);
                c.send(lrange("l", from, from));
                expected.add(array(model.get(from)));
                if (random.nextInt(3) == 0) {
                    long commit = h.commitPoint();
                    if (commit < submitted) {
                        mixed++;
                        h.stage.releaseThrough(commit + 1 + random.nextLong(submitted - commit));
                    }
                }
                if (i % 100 == 99) {
                    long last = submitted;
                    assertEquals(last, h.lastAssigned(), "seed " + seed);
                    StoreView.ListEntry now = h.view(v -> v.overlay().containsKey(key("l"))
                            ? v.overlay().get(key("l")).list() : v.committedEntries().get(key("l")).list());
                    assertEquals(1, now.generation(), "one generation throughout, seed " + seed);
                    assertEquals(0, now.head(), "every pop's index was used again, seed " + seed);
                }
            }
            h.view(v -> v.lastAssigned());
            h.stage.releaseAll();
            h.view(v -> v.commitPoint());
            List<Result> got = c.results();
            assertEquals(expected.size(), got.size(), "seed " + seed + ", fatal " + h.fatals);
            for (int i = 0; i < got.size(); i++) {
                assertEquals(expected.get(i), got.get(i), "reply " + i + ", seed " + seed);
            }
            assertTrue(mixed > ROUNDS / 10, "commits fell between pending writes " + mixed + " times");
            h.sync();
        }
    }

    /** The new element commits, or fails and leaves the pop or the original: never a mix. */
    @Test
    void aFailureBringsBackTheElementOfTheLastCommittedWrite() {
        for (int committed = 1; committed <= 3; committed++) {
            try (Harness h = new Harness()) {
                Client c = h.client();
                c.send(rpush("l", "a", "b"), lpop("l"), lpush("l", "z"), lrange("l", 0, -1));
                h.sync();
                h.stage.releaseThrough(committed);
                h.stage.failNow();
                Client after = h.client();
                after.send(lrange("l", 0, -1));
                h.sync();
                assertEquals(List.of(committed == 1 ? array("a", "b") : committed == 2 ? array("b") : array("z", "b")),
                        after.results(), "committed through " + committed);
                assertEquals(committed == 3 ? array("z", "b") : uncertainDependent(committed + 1), c.results().get(3));
            }
        }
    }
}
