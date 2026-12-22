package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.dbsize;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.mset;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 7: what {@code DBSIZE} counts, and what it waits for. */
class DbSizeTest {

    private static List<Result> now(Harness h, Command... commands) {
        Client c = h.client();
        c.send(commands);
        h.sync(); // also recomputes the count from the committed entries and the pending log
        return c.results();
    }

    private static Harness with(Command... setup) {
        Harness h = new Harness();
        h.client().send(setup);
        h.sync();
        h.stage.releaseAll();
        h.sync();
        return h;
    }

    /** Planted T16. A pending key counts, a pending delete does not, and the reply waits for both. */
    @Test
    void countsPendingKeysAndWaits() {
        try (Harness h = with(set("a", "1"), set("b", "1"))) {
            assertEquals(List.of(integer(2)), now(h, dbsize()), "nothing is pending, so nothing to wait for");
            Client writer = h.client();
            Client reader = h.client();
            writer.send(set("c", "1"), rpush("l", "x"), dbsize(), del("a"), dbsize());
            reader.send(dbsize());
            h.sync();
            assertEquals(List.of(), reader.results(), "DBSIZE counted pending writes and did not wait for them");
            h.stage.releaseThrough(4); // SET c and RPUSH l
            h.sync();
            assertEquals(List.of(Result.OK, integer(1), integer(4)), writer.results());
            assertEquals(List.of(), reader.results(), "the DEL it counted is still pending");
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(1), integer(3)), writer.results().subList(3, 5));
            assertEquals(List.of(integer(3)), reader.results());
        }
    }

    /** It depends on every pending write, also one that leaves the count as it is. */
    @Test
    void aFailureMakesTheReplyUncertainAndTheCountCommitted() {
        try (Harness h = with(set("a", "1"))) {
            Client reader = h.client();
            h.client().send(set("a", "2"), set("b", "1"), del("a"));
            reader.send(dbsize());
            h.sync();
            h.stage.failNow();
            h.sync();
            assertEquals(List.of(uncertainDependent(2)), reader.results());
            assertEquals(List.of(integer(1)), now(h, dbsize()), "after the failure only committed keys count, at once");
        }
    }

    @Test
    void countsAKeyOnceWhateverItsTypeAndHoweverOftenItIsWritten() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(mset("a", "1", "b", "2", "a", "3"), dbsize(), set("a", "4"), rpush("l", "x", "y"), hset("h", "f", "1", "g", "2"),
                    dbsize(), lpop("l"), dbsize(), lpop("l"), dbsize(), hdel("h", "f", "g"), dbsize(), del("a", "b", "a", "none"), dbsize());
            for (int release = 0; release <= 8; release++) {
                h.stage.releaseThrough(release);
                h.sync(); // the count is the same however much of it is committed
            }
            List<Result> r = c.results();
            assertEquals(List.of(integer(2), integer(4), integer(4), integer(3), integer(2), integer(0)),
                    List.of(r.get(1), r.get(5), r.get(7), r.get(9), r.get(11), r.get(13)));
        }
    }

    /** As Redis: an expired key counts until it is removed, by a command that finds it or by a slice. */
    @Test
    void anExpiredKeyCountsUntilItIsRemoved() {
        try (Harness h = with(setPx("a", "1", 10), setPx("b", "1", 10), set("c", "1"))) {
            h.clock.advance(11);
            assertEquals(List.of(integer(3), Result.NIL, integer(2)), now(h, dbsize(), get("a"), dbsize()));
            h.slices(1);
            assertEquals(List.of(integer(1)), now(h, dbsize()));
        }
    }

    /** An expired entry that a pending write replaces, or that may not be removed yet, is not counted twice or lost. */
    @Test
    void anExpiredKeyWrittenAgainCountsOnce() {
        try (Harness h = with(setPx("a", "1", 10), setPx("b", "1", 10))) {
            h.client().send(set("x", "1")); // pending from before the expiry, so nothing may be removed
            h.sync();
            h.clock.advance(11);
            Client c = h.client();
            c.send(get("a"), dbsize(), set("a", "2"), dbsize(), del("b"), dbsize());
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.NIL, integer(3), Result.OK, integer(3), integer(0), integer(3)), c.results());
            assertEquals(List.of(Result.NIL, integer(2)), now(h, get("b"), dbsize()));
        }
    }

    /** The count continues from the store the executor starts with. */
    @Test
    void startsFromTheStoreItIsGiven() {
        CommittedState store = new CommittedState();
        store.apply(new CommitRecord(1, 0, List.of(new Effect.Put(Cmd.key("a"), Cmd.bytes("1"), Expiry.NONE)), 0));
        try (Harness h = new Harness(ControllableCommitStage.paused(), Harness.settings(ManualClock.frozenAt(Harness.START)),
                new StartState(store, 0, 0))) {
            assertEquals(List.of(integer(1)), now(h, dbsize()));
        }
    }
}
