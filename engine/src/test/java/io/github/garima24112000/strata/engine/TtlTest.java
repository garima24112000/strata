package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 5: {@code TTL} and {@code PTTL}. */
class TtlTest {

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

    /** Redis: (at - now + 500) / 1000. Observed: PX 499 gives 0, PX 500 gives 1, PX 1500 gives 2, PX 1501 gives 2. */
    @Test
    void ttlRoundsToTheNearestSecondLikeRedis() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(0), integer(1), integer(2), integer(2)),
                    run(h, setPx("a", "v", 499), ttl("a"), setPx("b", "v", 500), ttl("b"), setPx("c", "v", 1_500), ttl("c"),
                            setPx("d", "v", 1_501), ttl("d")).stream().filter(r -> !r.equals(Result.OK)).toList());
            h.clock.advance(1);
            assertEquals(List.of(integer(1), integer(1_499)), run(h, ttl("c"), pttl("c")));
        }
    }

    @Test
    void aKeyIsLiveInItsLastMillisecond() {
        try (Harness h = new Harness()) {
            run(h, setPx("k", "v", 10));
            h.clock.advance(10);
            assertEquals(List.of(integer(0), bulk("v")), run(h, pttl("k"), get("k")));
            h.clock.advance(1);
            assertEquals(List.of(integer(-2), Result.NIL), run(h, pttl("k"), get("k")));
        }
    }

    @Test
    void absentIsMinusTwoAndNoExpiryIsMinusOne() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(-2), integer(-2), Result.OK, integer(-1), integer(-1)),
                    run(h, ttl("k"), pttl("k"), set("k", "v"), ttl("k"), pttl("k")));
        }
    }
}
