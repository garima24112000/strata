package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-003, sections 1 and 2: what each read sees, and what it depends on. */
class VisibilityTest {

    @Test
    void otherSessionsGetWaitsForCommit() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(set("k", "v2"));
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(), b.replies(), "another session saw an uncommitted value");
            assertEquals(1, h.held(b));

            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(bulk("v2")), b.results());
            assertEquals(2, b.replies().get(0).position(), "a read's position is the last assigned seq when it ran (A's SET, seq 2)");
        }
    }

    @Test
    void readOfPendingDeleteWaitsForCommit() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(del("k"));
            b.send(get("k"), exists("k"));
            h.sync();
            assertEquals(List.of(), b.replies(), "a read of a pending delete left before the delete was committed");

            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(Result.NIL, integer(0)), b.results());
            assertEquals(List.of(integer(1)), a.results());
        }
    }

    @Test
    void readOfACommittedKeyLeavesAtOnceWhileOtherKeysArePending() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(set("other", "x"));
            b.send(get("k"), exists("k", "nothing"));
            h.sync();
            assertEquals(List.of(bulk("v1"), integer(1)), b.results());
        }
    }

    @Test
    void ownPipelinedGetSeesThePendingValue() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            a.send(set("k", "v2"), get("k"));
            h.sync();
            assertEquals(List.of(), a.replies());
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, bulk("v2")), a.results());
        }
    }

    @Test
    void existsDependsOnTheHighestPendingSeqItRead() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            Client b = h.client();
            a.send(set("a", "1"), set("b", "2"));
            b.send(exists("a", "c", "a"));
            h.sync();
            assertEquals(List.of(), b.replies());

            h.stage.releaseThrough(1); // only seq 1 (key a) is needed
            h.sync();
            assertEquals(List.of(integer(2)), b.results(), "EXISTS counts a key named twice twice");
            assertEquals(List.of(Result.OK), a.results(), "seq 2 is still pending");
        }
    }

    @Test
    void deleteOfAMissingKeyChangesNothingAndLeavesAtOnce() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(del("missing"));
            h.sync();
            assertEquals(List.of(integer(0)), a.results());
            assertEquals(0, a.replies().get(0).seq());
            assertEquals(List.of(), h.stage.submittedSeqs());
        }
    }

    @Test
    void deleteOfAKeyWithAPendingDeleteWaitsForThatDelete() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(del("k"));
            b.send(del("k"));
            h.sync();
            assertEquals(List.of(), b.replies(), "it observed a pending delete, so it depends on it");
            assertEquals(List.of(1L, 2L), h.stage.submittedSeqs(), "the second DEL changes nothing and gets no seq");

            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(0)), b.results());
        }
    }
}
