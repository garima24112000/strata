package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hget;
import static io.github.garima24112000.strata.engine.Cmd.hgetall;
import static io.github.garima24112000.strata.engine.Cmd.hlen;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.pairs;
import static io.github.garima24112000.strata.engine.Cmd.readOnly;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-010, section 3: pending changes to a hash, who sees them, and when those replies leave. */
class HashVisibilityTest {

    private static Harness with(Command... setup) {
        Harness h = new Harness();
        h.client().send(setup);
        h.sync();
        h.stage.releaseAll();
        h.sync();
        return h;
    }

    private static List<Result> readNow(Harness h, Command... reads) {
        Client c = h.client();
        c.send(reads);
        h.sync();
        return c.results();
    }

    /** Timeline (c) (planted T13). */
    @Test
    void hgetallMergesPendingFields() {
        try (Harness h = with(hset("h", "f", "1", "g", "2"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(hset("h", "f", "9", "i", "3"), hdel("h", "g"));
            b.send(hgetall("h"), hlen("h"), hget("h", "g"), hget("h", "f"));
            h.sync();
            assertEquals(List.of(), a.results());
            assertEquals(List.of(), b.results(), "a read of a pending hash left before the hash was committed");
            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(integer(1)), a.results());
            assertEquals(List.of(), b.results());
            assertEquals(3, h.committedEntry("h").hash().fields().size(), "the first write alone is committed");
            h.stage.releaseThrough(3);
            h.sync();
            assertEquals(List.of(integer(1), integer(1)), a.results());
            assertEquals(Map.of("f", "9", "i", "3"), pairs(b.results().get(0)));
            assertEquals(List.of(integer(2), Result.NIL, bulk("9")), b.results().subList(1, 4));
            assertEquals(0, h.overlaySize());
        }
    }

    /** Timeline (c) with a failure after each prefix: exactly the committed part remains. */
    @Test
    void aFailureLeavesTheCommittedFields() {
        for (int committed = 0; committed <= 1; committed++) {
            try (Harness h = with(hset("h", "f", "1", "g", "2"))) {
                Client a = h.client();
                Client b = h.client();
                a.send(hset("h", "f", "9", "i", "3"), hdel("h", "g"));
                b.send(hgetall("h"));
                h.sync();
                h.stage.releaseThrough(1 + committed);
                h.stage.failNow();
                h.sync();
                long f = 2 + committed;
                assertEquals(committed == 0 ? List.of(uncertainWrite(f), uncertainWrite(f)) : List.of(integer(1), uncertainWrite(f)),
                        a.results());
                assertEquals(List.of(uncertainDependent(f)), b.results());
                assertEquals(committed == 0 ? Map.of("f", "1", "g", "2") : Map.of("f", "9", "g", "2", "i", "3"),
                        pairs(readNow(h, hgetall("h")).get(0)));
                assertEquals(List.of(readOnly(f), readOnly(f)), readNow(h, hset("h", "x", "1"), hdel("h", "f")));
            }
        }
    }

    /** G-1: the dependency is per key, so a read of an untouched field waits too; another key's does not. */
    @Test
    void aReadOfAnotherFieldWaits() {
        try (Harness h = with(hset("h", "a", "1"), hset("other", "a", "1"))) {
            h.client().send(hset("h", "b", "2"));
            Client b = h.client();
            Client c = h.client();
            b.send(hget("h", "a"));
            c.send(hget("other", "a"));
            h.sync();
            assertEquals(List.of(), b.results());
            assertEquals(List.of(bulk("1")), c.results());
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(bulk("1")), b.results());
        }
    }

    /** An HDEL that finds nothing because of a pending HDEL depends on that one. */
    @Test
    void anHdelThatChangesNothingDependsOnWhatItSaw() {
        try (Harness h = with(hset("h", "a", "1", "b", "2"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(hdel("h", "a"));
            b.send(hdel("h", "a"));
            h.sync();
            assertEquals(List.of(), b.results());
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainWrite(2)), a.results());
            assertEquals(List.of(uncertainDependent(2)), b.results());
            assertEquals(List.of(bulk("1")), readNow(h, hget("h", "a")));
        }
    }

    /** A later pending change to a field survives the commit of an earlier one. */
    @Test
    void aFieldChangedTwiceShowsTheLaterValueThroughout() {
        try (Harness h = with(hset("h", "f", "0", "g", "0"))) {
            Client a = h.client();
            a.send(hset("h", "f", "1"), hdel("h", "f"), hset("h", "f", "3"));
            h.sync();
            for (long seq = 2; seq <= 4; seq++) {
                Client b = h.client();
                b.send(hgetall("h"));
                h.sync();
                assertEquals(Map.of("f", "3", "g", "0"), pendingFields(h, seq));
                h.stage.releaseThrough(seq);
                h.sync(); // checks the overlay against the pending log
            }
            assertEquals(List.of(integer(0), integer(1), integer(1)), a.results());
            assertEquals(Map.of("f", "3", "g", "0"), pairs(readNow(h, hgetall("h")).get(0)));
        }
    }

    private static Map<String, String> pendingFields(Harness h, long seq) {
        StoreView.PendingEntry e = h.overlayEntry("h");
        assertTrue(e.seq() >= seq);
        Map<String, String> fields = new java.util.TreeMap<>();
        e.hash().fields().forEach((f, v) -> fields.put(f.toString(), Cmd.text(v)));
        return fields;
    }

    /** A hash of another generation shows nothing of the committed one, before and after each commit. */
    @Test
    void anHsetAfterAPendingDeleteStartsANewHash() {
        try (Harness h = with(hset("h", "old1", "1", "old2", "2"))) {
            for (Command gone : List.of(del("h"), hdel("h", "x", "y"), set("h", "s"))) {
                long before = h.lastAssigned();
                Client c = h.client();
                c.send(gone);
                if (gone instanceof Command.Set) {
                    c.send(del("h"));
                }
                c.send(hset("h", "x", "1"), hgetall("h"), hset("h", "y", "2"), hget("h", "old1"), hlen("h"));
                h.sync();
                assertEquals(Map.of("x", "1", "y", "2"), pendingFields(h, before + 1));
                h.stage.releaseThrough(h.lastAssigned() - 1); // all but the second HSET
                h.sync();
                assertEquals(Map.of("x", "1", "y", "2"), pendingFields(h, before + 1));
                h.stage.releaseAll();
                h.sync();
                List<Result> r = c.results().subList(c.results().size() - 5, c.results().size());
                assertEquals(Map.of("x", "1"), pairs(r.get(1)));
                assertEquals(List.of(integer(1), Result.NIL, integer(2)), r.subList(2, 5));
                assertEquals(List.of(integer(2)), readNow(h, hlen("h")));
                assertEquals(array(), readNow(h, hgetall("absent")).get(0));
            }
        }
    }
}
