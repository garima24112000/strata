package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.persist;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setEx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 5: {@code PERSIST}. */
class PersistTest {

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
    void persistRemovesAnExpiryWithAnExpireEffect() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(1), integer(-1)), run(h, setEx("k", "v", 100), persist("k"), ttl("k")));
            assertEquals(List.of(new Effect.Expire(key("k"), Expiry.NONE)), h.submitted().get(1).effects());
            assertEquals(0, h.volatileCount());
        }
    }

    @Test
    void persistOfAKeyWithoutExpiryOrAnAbsentKeyChangesNothing() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(0), integer(0)), run(h, set("k", "v"), persist("k"), persist("nokey")));
            assertEquals(1, h.lastAssigned());
        }
    }

    @Test
    void persistOfAnExpiredKeyGivesZero() {
        try (Harness h = new Harness()) {
            run(h, setEx("k", "v", 1));
            h.clock.advance(1_001);
            assertEquals(List.of(integer(0), integer(-2)), run(h, persist("k"), ttl("k")));
        }
    }
}
