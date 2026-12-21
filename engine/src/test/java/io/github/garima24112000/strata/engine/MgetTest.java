package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 7: {@code MGET}. */
class MgetTest {

    /**
     * The highest pending seq among the keys it consulted, wherever that key is in the list: here
     * the middle one (planted E13 takes the last key's).
     */
    @Test
    void mgetDependsOnTheHighestPendingSeqItRead() {
        try (Harness h = new Harness()) {
            h.commitInitial("c", "c0", 10);
            Client w = h.client();
            w.send(set("a", "a1"), set("b", "b1"), set("z", "z1")); // seqs 11, 12, 13
            h.sync();
            h.stage.releaseThrough(11);
            h.sync();
            Client r = h.client();
            r.send(mget("a", "b", "c", "a"));
            h.sync();
            assertEquals(List.of(), r.results(), "b is pending at seq 12");
            h.stage.releaseThrough(12);
            h.sync();
            assertEquals(List.of(array("a1", "b1", "c0", "a1")), r.results());
        }
        try (Harness h = new Harness()) {
            Client w = h.client();
            w.send(set("a", "a1"), set("b", "b1"), set("c", "c1")); // seqs 1, 2, 3
            h.sync();
            Client r = h.client();
            r.send(mget("a", "c", "b"));
            h.sync();
            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(), r.results(), "c, the middle key, is pending at seq 3");
            h.stage.releaseThrough(3);
            h.sync();
            assertEquals(List.of(array("a1", "c1", "b1")), r.results());
        }
    }

    @Test
    void aKeyNamedTwiceAppearsTwiceAndAbsentKeysAreNil() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(set("a", "1"), mget("a", "missing", "a", "a"), mget("missing"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, array("1", null, "1", "1"), array((String) null)), c.results());
        }
    }

    /** One time for every key: two keys expiring at the same millisecond are judged alike. */
    @Test
    void expiredKeysAreNilAndEveryKeyIsJudgedAtOneTime() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("a", "1", 10), setPx("b", "2", 10), set("p", "3"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            h.clock.advance(10);
            h.clock.tickPerReading(true); // a reading per key would see b one millisecond later than a
            c.send(mget("a", "b", "p"));
            h.sync();
            h.clock.tickPerReading(false);
            h.clock.advance(5);
            c.send(mget("a", "b", "p"));
            h.sync();
            assertEquals(List.of(Result.OK, Result.OK, Result.OK, array("1", "2", "3"), array(null, null, "3")), c.results());
        }
    }

    /** RESP2 cannot carry a per-element error: a failed dependency turns the whole reply into the error. */
    @Test
    void aFailedDependencyTurnsTheWholeReplyIntoTheError() {
        try (Harness h = new Harness()) {
            h.commitInitial("a", "a0", 10);
            Client w = h.client();
            w.send(set("b", "b1")); // seq 11
            h.sync();
            Client r = h.client();
            r.send(mget("a", "b"));
            h.sync();
            h.stage.failNow();
            r.send(mget("a", "b"));
            h.sync();
            assertEquals(List.of(uncertainDependent(11), array("a0", null)), r.results());
        }
    }

    /** ADR-009, section 7a: the elements are the stored arrays themselves; nothing is copied. */
    @Test
    void theElementsAreTheStoredArrays() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(set("a", "1"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            byte[] stored = h.view(v -> v.committed().get(Cmd.key("a")));
            c.send(mget("a", "a"));
            h.sync();
            Result.Array reply = (Result.Array) c.results().get(1);
            assertSame(stored, reply.values()[0]);
            assertSame(stored, reply.values()[1]);
        }
    }
}
