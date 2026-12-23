package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.llen;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 3: timelines (a), (b) and (e), each with a commit and with a failure, and new generations. */
class ListVisibilityTest {

    /** An engine whose committed state is what {@code setup} leaves. */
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

    /** Timeline (a), steps 1 to 3a (planted T1). */
    @Test
    void readOfAPendingPushWaitsForItsCommit() {
        try (Harness h = with(rpush("l", "a"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(rpush("l", "b"));
            b.send(lrange("l", 0, -1), llen("l"), exists("l"));
            h.sync();
            assertEquals(List.of(), b.results(), "a read of a pending push left before the push was committed");
            assertEquals(List.of(), a.results());
            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(integer(2)), a.results());
            assertEquals(List.of(array("a", "b"), integer(2), integer(1)), b.results());
            assertEquals(0, h.overlaySize());
        }
    }

    /** Timeline (a), step 3b. */
    @Test
    void aFailedPushIsNeverSeen() {
        try (Harness h = with(rpush("l", "a"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(rpush("l", "b"));
            b.send(lrange("l", 0, -1));
            h.sync();
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainWrite(2)), a.results());
            assertEquals(List.of(uncertainDependent(2)), b.results());
            assertEquals(List.of(array("a"), integer(1)), readNow(h, lrange("l", 0, -1), llen("l")));
            assertEquals(List.of(Cmd.readOnly(2), Cmd.readOnly(2)), readNow(h, rpush("l", "c"), lpop("l")));
        }
    }

    /** Timeline (b), step 4a: a pop of a pending push that fails. Nobody receives the element. */
    @Test
    void aPopOfAFailedPushReturnsNoElement() {
        try (Harness h = with(rpush("l", "a"))) {
            Client a = h.client();
            Client b = h.client();
            Client c = h.client();
            a.send(rpush("l", "b"));
            b.send(rpop("l"));
            c.send(llen("l"));
            h.sync();
            assertEquals(List.of(), b.results(), "a popped value left before the pop was committed");
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainWrite(2)), a.results());
            assertEquals(List.of(uncertainWrite(2)), b.results());
            assertEquals(List.of(uncertainDependent(2)), c.results());
            assertEquals(List.of(array("a")), readNow(h, lrange("l", 0, -1)));
        }
    }

    /** Timeline (b), step 4b (planted T8): the push commits and the pop fails, so the element is still there. */
    @Test
    void aFailedPopLeavesTheList() {
        try (Harness h = with(rpush("l", "a", "b"))) { // the same with nothing else pending
            Client b = h.client();
            b.send(lpop("l"));
            h.sync();
            assertEquals(2, h.committedEntry("l").list().elements().size(), "a pending pop changed committed state");
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainWrite(2)), b.results());
            assertEquals(List.of(array("a", "b")), readNow(h, lrange("l", 0, -1)));
        }
        try (Harness h = with(rpush("l", "a"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(rpush("l", "b"));
            b.send(rpop("l"), lpop("l", 5));
            h.sync();
            h.stage.releaseThrough(2);
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(integer(2)), a.results());
            assertEquals(List.of(uncertainWrite(3), uncertainWrite(3)), b.results());
            assertEquals(List.of(array("a", "b"), integer(2)), readNow(h, lrange("l", 0, -1), llen("l")));
        }
    }

    /** Timeline (e), step 4a: a list that becomes empty and is created again loses its expiry. */
    @Test
    void aListEmptiedAndCreatedAgainIsNew() {
        try (Harness h = with(rpush("l", "a"), expire("l", 100))) {
            Client a = h.client();
            Client b = h.client();
            a.send(lpop("l"));
            b.send(exists("l"), rpush("l", "z"), ttl("l"), lrange("l", 0, -1));
            h.sync();
            assertEquals(List.of(), b.results());
            h.stage.releaseThrough(3);
            h.sync();
            assertEquals(List.of(bulk("a")), a.results());
            assertEquals(List.of(integer(0)), b.results());
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(0), integer(1), integer(-1), array("z")), b.results());
            assertEquals(4, h.committedEntry("l").list().generation(), "the generation is the creating write's seq");
        }
    }

    /** Timeline (e), step 4b. */
    @Test
    void anEmptiedListStaysAbsentWhenItsNewVersionFails() {
        try (Harness h = with(rpush("l", "a"), expire("l", 100))) {
            Client a = h.client();
            Client b = h.client();
            a.send(lpop("l"));
            b.send(exists("l"), rpush("l", "z"));
            h.sync();
            h.stage.releaseThrough(3);
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(bulk("a")), a.results());
            assertEquals(List.of(integer(0), uncertainWrite(4)), b.results());
            assertEquals(List.of(integer(0), array()), readNow(h, exists("l"), lrange("l", 0, -1)));
            assertEquals(0, h.volatileCount());
        }
    }

    /** Planted T9: a list of another generation shows nothing of the committed one, before and after each commit. */
    @Test
    void aPushAfterAPendingDeleteStartsANewList() {
        try (Harness h = with(rpush("l", "old1", "old2", "old3"))) {
            Client c = h.client();
            c.send(del("l"), lpush("l", "x"));
            StoreView.ListEntry pending = h.view(v -> v.overlay().get(key("l")).list());
            assertEquals(List.of("x"), pending.elements().stream().map(Cmd::text).toList(), "the deleted list shows through");
            assertEquals(3, pending.generation());
            c.send(rpush("l", "y"), lrange("l", 0, -1), lpop("l", 9), lrange("l", 0, -1), llen("l"));
            h.sync();
            h.stage.releaseThrough(3); // the delete and the first push
            h.sync();
            assertEquals(List.of("x"), h.committedEntry("l").list().elements().stream().map(Cmd::text).toList());
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(1), integer(1), integer(2), array("x", "y"), array("x", "y"), array(), integer(0)),
                    c.results());
        }
    }

    /** A pop with count 0, or of a key a pending pop emptied, changes nothing but waits for what it saw. */
    @Test
    void popsThatChangeNothingDependOnWhatTheySaw() {
        try (Harness h = with(rpush("l", "a"))) {
            Client a = h.client();
            Client b = h.client();
            a.send(rpush("l", "b"));
            b.send(lpop("l", 0));
            a.send(lpop("l", 2));
            Client c = h.client();
            c.send(lpop("l"), rpop("l", 3));
            h.sync();
            assertEquals(3, h.lastAssigned());
            assertEquals(List.of(), b.results());
            assertEquals(List.of(), c.results());
            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(array()), b.results());
            assertEquals(List.of(), c.results());
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainDependent(3), uncertainDependent(3)), c.results());
        }
    }
}
