package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 2: a commit moves only its own run into committed state. */
class ListCommitOrderTest {

    private static List<String> committed(Harness h, String key) {
        StoreView.Entry e = h.committedEntry(key);
        return e == null ? null : e.list().elements().stream().map(Cmd::text).toList();
    }

    /** Planted T10. */
    @Test
    void twoPendingPushesCommitInSeqOrder() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(rpush("l", "a"), rpush("l", "b"), lpush("l", "c"));
            h.sync();
            h.stage.releaseThrough(1);
            Client b = h.client();
            b.send(lrange("l", 0, -1));
            h.client().send(rpush("l", "d"));
            h.stage.releaseThrough(2);
            Client late = h.client();
            late.send(lrange("l", 0, -1));
            h.sync();
            assertEquals(List.of("a", "b"), committed(h, "l"));
            assertEquals(4, h.overlaySeq("l"));
            assertEquals(List.of(), b.results(), "it read the push with seq 3");
            h.stage.releaseThrough(3);
            h.sync();
            assertEquals(List.of(array("c", "a", "b")), b.results());
            assertEquals(List.of(), late.results(), "it read the push with seq 4");
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(array("c", "a", "b", "d")), late.results());
            assertEquals(0, h.overlaySize());
        }
    }

    /** Every interleaving of commits with pops that reach through runs and the window from both ends. */
    @Test
    void eachCommitLeavesExactlyItsPrefix() {
        Command[] script = {rpush("l", "a", "b", "c"), lpush("l", "d", "e"), rpop("l", 2), rpush("l", "f", "g"), lpop("l", 3),
            lpush("l", "h"), rpop("l", 1), lpop("l", 1), rpush("l", "i"), rpop("l", 2), rpush("l", "j", "k"), lpop("l", 1)};
        List<List<String>> after = List.of(List.of("a", "b", "c"), List.of("e", "d", "a", "b", "c"), List.of("e", "d", "a"),
                List.of("e", "d", "a", "f", "g"), List.of("f", "g"), List.of("h", "f", "g"), List.of("h", "f"), List.of("f"),
                List.of("f", "i"), List.of(), List.of("j", "k"), List.of("k"));
        for (int from = 0; from <= script.length; from++) { // commits through `from` before the rest is sent
            try (Harness h = new Harness()) {
                Client c = h.client();
                for (int i = 0; i < script.length; i++) {
                    if (i == from) {
                        h.sync();
                        h.stage.releaseThrough(from);
                    }
                    c.send(script[i]);
                }
                for (int s = Math.max(from, 1); s <= script.length; s++) {
                    h.sync(); // compares the overlay with a recomputation from the pending log
                    h.stage.releaseThrough(s);
                    h.sync();
                    List<String> expected = after.get(s - 1);
                    assertEquals(expected.isEmpty() ? null : expected, committed(h, "l"), "from " + from + ", after seq " + s);
                }
            }
        }
    }
}
