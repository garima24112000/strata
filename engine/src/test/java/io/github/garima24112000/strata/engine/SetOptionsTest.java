package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.invalidExpire;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setEx;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 5: {@code SET} with {@code NX}, {@code XX}, {@code EX}, {@code PX}. */
class SetOptionsTest {
    private static final long S = Harness.START;

    /** Runs the commands in order with every write committed at once; returns the replies. */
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
    void plainSetClearsTheTtl() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(100), Result.OK, integer(-1)),
                    run(h, setEx("k", "v", 100), ttl("k"), set("k", "v2"), ttl("k")));
            assertEquals(Expiry.NONE, h.committedEntry("k").at());
            assertEquals(0, h.volatileCount());
        }
    }

    @Test
    void setXxOnAKeyWithATtlSetsAndClearsIt() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, Result.OK, integer(-1), bulk("v2")),
                    run(h, setEx("k", "v", 100), set("k", "v2", Command.Condition.XX, 0), ttl("k"), get("k")));
        }
    }

    @Test
    void conditionsNotMetChangeNothingAndGetNoSeq() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, Result.NIL, Result.NIL, bulk("v")),
                    run(h, set("k", "v"), set("k", "x", Command.Condition.NX, 0), set("absent", "x", Command.Condition.XX, 0), get("k")));
            assertEquals(1, h.lastAssigned());
        }
    }

    @Test
    void nxOnAnExpiredKeySetsWithoutATtlUnlessGiven() {
        try (Harness h = new Harness()) {
            run(h, setPx("k", "v", 10));
            h.clock.advance(11);
            assertEquals(List.of(Result.OK, integer(-1), bulk("v2")),
                    run(h, set("k", "v2", Command.Condition.NX, 0), ttl("k"), get("k")));
        }
    }

    @Test
    void anExpiryIsStoredAsAnAbsoluteTimeFromTheCommandsTime() {
        try (Harness h = new Harness()) {
            h.clock.advance(123);
            Client c = h.client();
            c.send(setPx("k", "v", 1_000), setEx("j", "v", 7));
            h.sync();
            List<CommitRecord> records = h.submitted();
            assertEquals(new Effect.Put(Cmd.key("k"), Cmd.bytes("v"), S + 123 + 1_000).at(),
                    ((Effect.Put) records.get(0).effects().get(0)).at());
            assertEquals(S + 123 + 7_000, ((Effect.Put) records.get(1).effects().get(0)).at());
        }
    }

    /** The overflow boundary depends on the executor's time; exact with the manual clock. */
    @Test
    void expiryOverflowIsCheckedAtTheCommandsTime() {
        try (Harness h = new Harness()) {
            long maxMs = Long.MAX_VALUE - S;
            long maxS = maxMs / 1000;
            assertEquals(List.of(Result.OK, invalidExpire("set"), Result.OK, invalidExpire("set"), invalidExpire("set")),
                    run(h, setPx("a", "v", maxMs), setPx("b", "v", maxMs + 1), setEx("c", "v", maxS), setEx("d", "v", maxS + 1),
                            setEx("e", "v", Long.MAX_VALUE / 1000 + 1)));
            assertEquals(Long.MAX_VALUE, h.committedEntry("a").at());
            assertEquals(2, h.lastAssigned(), "the errors got no seq");
        }
    }

    @Test
    void anExpiryErrorComesBeforeTheCondition() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, invalidExpire("set")),
                    run(h, set("k", "v"), set("k", "v", Command.Condition.NX, Long.MAX_VALUE)));
        }
    }
}
