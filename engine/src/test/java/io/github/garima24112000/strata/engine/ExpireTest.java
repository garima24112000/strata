package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.invalidExpire;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.pexpire;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setEx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 5: {@code EXPIRE} and {@code PEXPIRE}. */
class ExpireTest {
    private static final long S = Harness.START;

    private static List<Result> run(Harness h, Command... commands) {
        Client c = h.client();
        for (Command command : commands) {
            c.send(command);
            h.sync();
            h.stage.releaseAll();
            h.sync();
        }
        return c.results();
    }

    @Test
    void expiryIsStoredAsAnAbsoluteTime() {
        try (Harness h = new Harness()) {
            run(h, set("k", "v"));
            h.clock.advance(500);
            Client c = h.client();
            c.send(expire("k", 10));
            h.sync();
            CommitRecord record = h.submitted().get(1);
            assertEquals(List.of(new Effect.Expire(key("k"), S + 500 + 10_000)), record.effects());
            h.stage.releaseAll();
            h.sync();
            assertEquals(S + 500 + 10_000, h.committedEntry("k").at());
            h.clock.advance(1_000);
            assertEquals(List.of(integer(9_000)), run(h, pttl("k")));
        }
    }

    @Test
    void aTimeAtOrBeforeNowDeletesTheKey() {
        try (Harness h = new Harness()) {
            run(h, set("a", "1"), set("b", "1"), set("c", "1"), set("d", "1"));
            assertEquals(List.of(integer(1), integer(1), integer(1), integer(1), integer(-2), integer(-2), integer(-2), integer(-2)),
                    run(h, expire("a", 0), expire("b", -5), pexpire("c", 0), pexpire("d", -1), ttl("a"), ttl("b"), ttl("c"), ttl("d")));
            assertEquals(0, h.committedSize());
            assertEquals(List.of(new Effect.Delete(key("a"))), h.submitted().get(4).effects());
        }
    }

    @Test
    void anAbsentKeyGivesZeroAndNoSeq() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(0), integer(0)), run(h, expire("nokey", 10), pexpire("nokey", 10)));
            assertEquals(0, h.lastAssigned());
        }
    }

    @Test
    void expireReplacesTheTtl() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(1), integer(5)), run(h, setEx("k", "v", 100), expire("k", 5), ttl("k")));
        }
    }

    /** Boundaries are exact with the manual clock; range errors come before the key is looked at. */
    @Test
    void outOfRangeTimesAreErrorsWithNoSeq() {
        try (Harness h = new Harness()) {
            run(h, set("k", "v"));
            long maxMs = Long.MAX_VALUE - S;
            assertEquals(List.of(
                    invalidExpire("expire"), invalidExpire("expire"), invalidExpire("expire"), invalidExpire("expire"),
                    invalidExpire("pexpire"), invalidExpire("expire")),
                    run(h, expire("k", Long.MAX_VALUE / 1000 + 1), expire("k", Long.MIN_VALUE / 1000 - 1),
                            expire("k", Long.MIN_VALUE), expire("k", maxMs / 1000 + 1), pexpire("k", maxMs + 1),
                            expire("nokey", Long.MAX_VALUE)));
            assertEquals(1, h.lastAssigned());
            assertEquals(List.of(integer(1), integer(1), integer(-1)), run(h, pexpire("k", maxMs), Cmd.persist("k"), ttl("k")));
            assertEquals(List.of(integer(1), integer(1)), run(h, expire("k", maxMs / 1000), expire("k", Long.MIN_VALUE / 1000)));
            assertEquals(List.of(Result.NIL), run(h, get("k")), "the most negative accepted time deletes");
            run(h, set("k", "v"));
            assertEquals(List.of(integer(1), Result.NIL), run(h, pexpire("k", Long.MIN_VALUE), get("k")));
        }
    }
}
