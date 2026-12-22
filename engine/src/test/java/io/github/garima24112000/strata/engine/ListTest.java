package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.llen;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.mset;
import static io.github.garima24112000.strata.engine.Cmd.persist;
import static io.github.garima24112000.strata.engine.Cmd.pexpire;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 5: pushes, pops and LLEN, and the existing commands on a list. */
class ListTest {

    /** Sends the commands on one session with commits running after each batch; returns the results. */
    private static List<Result> run(Harness h, Command... commands) {
        Client c = h.client();
        c.send(commands);
        h.sync();
        h.stage.releaseAll();
        h.sync();
        return c.results();
    }

    @Test
    void pushesAddAtTheirEndInTheOrderSent() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(3), integer(5), integer(6), array("z", "c", "b", "a", "x", "y"), integer(6)),
                    run(h, lpush("l", "a", "b", "c"), rpush("l", "x", "y"), lpush("l", "z"), lrange("l", 0, -1), llen("l")));
            assertEquals(List.of(integer(0), array()), run(h, llen("absent"), lrange("absent", 0, -1)));
        }
    }

    @Test
    void popsReturnElementsInPopOrder() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(6), bulk("a"), bulk("f"), array("b", "c"), array("e"), array("d")),
                    run(h, rpush("l", "a", "b", "c", "d", "e", "f"), lpop("l"), rpop("l"), lpop("l", 2), rpop("l", 1),
                            rpop("l", 100)));
            assertEquals(List.of(integer(3), array("c", "b", "a")), run(h, rpush("m", "a", "b", "c"), rpop("m", 3)));
        }
    }

    /** The reply's shape depends on whether a count was sent and whether the key exists. */
    @Test
    void popsOfAbsentKeysAndOfNothingAreNotWrites() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.NIL, Result.NIL, Result.NIL_ARRAY, Result.NIL_ARRAY, Result.NIL_ARRAY),
                    run(h, lpop("absent"), rpop("absent"), lpop("absent", 0), lpop("absent", 5), rpop("absent", 1)));
            assertEquals(List.of(integer(1), array(), array("a")), run(h, rpush("l", "a"), lpop("l", 0), lrange("l", 0, -1)));
            assertEquals(1, h.lastAssigned(), "only the push got a seq");
        }
    }

    /** L-4 (planted T2): the pop that empties a list deletes the key, committed or pending. */
    @Test
    void popOfTheLastElementRemovesTheKey() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(1), bulk("a"), integer(0), integer(0), integer(-2)),
                    run(h, rpush("l", "a"), lpop("l"), exists("l"), llen("l"), ttl("l")));
            assertEquals(List.of(Result.NIL), run(h, lpop("l")));
            assertEquals(0, h.committedSize());
            assertTrue(h.submitted().get(1).effects().get(0) instanceof Effect.Delete, "one Delete, not an empty list");
            assertEquals(List.of(integer(3), array("c", "b", "a"), integer(0)),
                    run(h, rpush("l", "a", "b", "c"), rpop("l", 3), exists("l")));
            assertEquals(0, h.committedSize());
        }
    }

    /** Section 1: a record holds the pushed elements and the header, however long the list is. */
    @Test
    void recordsHoldOnlyWhatTheWriteChanges() {
        try (Harness h = new Harness()) {
            run(h, rpush("l", "a", "b"), lpush("l", "c", "d"), lpop("l"), expire("l", 100), persist("l"));
            List<Effect.ListWrite> w = h.submitted().stream().map(r -> (Effect.ListWrite) r.effects().get(0)).toList();
            long at = Harness.START + 100_000;
            assertEquals(List.of(new ListHeader(1, 0, 2, Expiry.NONE), new ListHeader(1, -2, 2, Expiry.NONE),
                    new ListHeader(1, -1, 2, Expiry.NONE), new ListHeader(1, -1, 2, at), new ListHeader(1, -1, 2, Expiry.NONE)),
                    w.stream().map(Effect.ListWrite::header).toList());
            assertEquals(List.of(2, 2, 0, 0, 0), w.stream().map(e -> e.elements().length).toList());
            assertEquals(-2, w.get(1).first());
            assertEquals("d", Cmd.text(w.get(1).elements()[0]), "elements are in index order: the last one sent is the head");
        }
    }

    @Test
    void expiryBelongsToTheKey() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(2), integer(1), integer(3), integer(100), bulk("a"), integer(100), integer(1), integer(-1),
                    integer(0), integer(1), integer(99_000), integer(1), integer(0)),
                    run(h, rpush("l", "a", "b"), expire("l", 100), rpush("l", "c"), ttl("l"), lpop("l"), ttl("l"), persist("l"),
                            ttl("l"), persist("l"), pexpire("l", 99_000), pttl("l"), pexpire("l", -1), exists("l")));
            assertEquals(0, h.volatileCount());
            // An expired list is absent, and a list created again starts without an expiry.
            assertEquals(List.of(integer(2), integer(1)), run(h, rpush("e", "a", "b"), pexpire("e", 10)));
            assertEquals(1, h.volatileCount(), "one entry in the volatile set, however long the list");
            h.clock.advance(11);
            assertEquals(List.of(array(), Result.NIL, integer(0), integer(1), array("new"), integer(-1)),
                    run(h, lrange("e", 0, -1), lpop("e"), llen("e"), rpush("e", "new"), lrange("e", 0, -1), ttl("e")));
            assertEquals(0, h.volatileCount());
        }
    }

    @Test
    void setAndMsetReplaceAListAndClearItsExpiry() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(1), integer(1), Result.OK, bulk("s"), integer(-1)),
                    run(h, rpush("l", "a"), expire("l", 100), set("l", "s"), get("l"), ttl("l")));
            assertEquals(List.of(integer(1), Result.OK, array("1", "2")),
                    run(h, rpush("m", "a"), mset("m", "1", "n", "2"), mget("m", "n")));
            assertEquals(List.of(integer(1), Result.NIL, Result.OK, bulk("x")),
                    run(h, rpush("x", "a"), set("x", "y", Command.Condition.NX, 0), set("x", "x", Command.Condition.XX, 0), get("x")));
        }
    }

    @Test
    void delAndExistsWorkOnLists() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(2), Result.OK, integer(3), integer(2), integer(0), integer(0)),
                    run(h, rpush("l", "a", "b"), set("s", "v"), exists("l", "l", "s"), del("l", "s", "absent"), exists("l"), llen("l")));
            assertTrue(h.submitted().get(2).effects().stream().allMatch(e -> e instanceof Effect.Delete));
        }
    }

    /** E-5 with a list: a committed list that has expired stays while an earlier pending write needs its elements. */
    @Test
    void anExpiredListIsKeptWhileAPendingWriteNeedsIt() {
        try (Harness h = new Harness()) {
            run(h, rpush("l", "a"), pexpire("l", 5));
            Client c = h.client();
            c.send(rpush("l", "b"), persist("l"), set("other", "x"));
            h.sync();
            h.clock.advance(10);
            assertEquals(List.of(new StoreView.Slice(32, 0, 32)), h.slices(1), "expired, but blocked");
            h.stage.releaseAll();
            c.send(lrange("l", 0, -1), ttl("l"));
            h.sync();
            assertEquals(List.of(integer(2), integer(1), Result.OK, array("a", "b"), integer(-1)), c.results());
        }
    }

    @Test
    void elementsAreAnyBytes() {
        try (Harness h = new Harness()) {
            byte[] all = new byte[256];
            for (int i = 0; i < 256; i++) {
                all[i] = (byte) i;
            }
            Client c = h.client();
            c.send(new Command.Push(key("l"), false, new byte[][] {all, new byte[0], new byte[1 << 20]}), lrange("l", 0, -1));
            h.sync(); // the push is submitted: the release below commits it before it returns
            h.stage.releaseThrough(1);
            h.sync();
            byte[][] got = ((Result.Array) c.results().get(1)).values();
            assertArrayEquals(all, got[0]);
            assertEquals(0, got[1].length);
            assertEquals(1 << 20, got[2].length);
        }
    }
}
