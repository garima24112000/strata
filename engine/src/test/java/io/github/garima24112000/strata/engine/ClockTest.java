package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** ADR-009, section 1: one floored clock reading per command; jumps are logged. */
class ClockTest {

    /**
     * Two keys expire at the same millisecond; {@code EXISTS a b} runs in that millisecond with a
     * clock that moves 1 ms on every reading. One reading per command judges both keys at once.
     */
    @Test
    void oneCommandSeesOneTime() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("a", "1", 10), setPx("b", "1", 10)); // both expire at START + 10
            h.sync();
            h.stage.releaseAll();
            h.clock.set(Harness.START + 10); // the last millisecond in which both are live
            h.clock.tickPerReading(true);
            long before = h.clock.readings();
            c.send(exists("a", "b"));
            h.sync();
            assertEquals(1, h.clock.readings() - before, "one clock reading for the command");
            assertEquals(integer(2), c.results().get(2), "both keys judged at one time");
        }
    }

    /**
     * A pending key (so lazy removal cannot hide the bug) is read as expired; then the clock goes
     * back past its expiry. The floor keeps the executor's time, so the key stays expired.
     */
    @Test
    void aKeySeenExpiredStaysExpiredWhenTheClockGoesBack() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("k", "v", 10)); // seq 1, pending, at = START + 10
            h.sync();
            h.clock.advance(20);
            c.send(get("k"), pttl("k"));
            h.sync();
            h.clock.back(15); // the clock now reads START + 5, before the expiry
            c.send(get("k"), pttl("k"));
            h.sync();
            assertEquals(Harness.START + 20, (long) h.view(StoreView::now), "the floor holds the time");
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, Result.NIL, integer(-2), Result.NIL, integer(-2)), c.results());
        }
    }

    @Test
    void aBackwardJumpIsLoggedOncePerJump() {
        List<String> log = new CopyOnWriteArrayList<>();
        ManualClock clock = ManualClock.frozenAt(Harness.START);
        try (Harness h = new Harness(ControllableCommitStage.paused(), Harness.settings(clock).withLog(log::add))) {
            Client c = h.client();
            c.send(Cmd.ping());
            h.sync();
            clock.back(500); // less than 1 s behind: not logged
            c.send(Cmd.ping());
            h.sync();
            assertEquals(List.of(), log);
            clock.back(1_500); // 2 s behind
            c.send(Cmd.ping());
            h.sync();
            clock.back(100); // still the same jump: no second line
            c.send(Cmd.ping());
            h.sync();
            assertEquals(1, log.size(), log.toString());
            assertTrue(log.get(0).contains("2000 ms before the executor's time"), log.get(0));
        }
    }

    @Test
    void aForwardJumpIsLogged() {
        List<String> log = new CopyOnWriteArrayList<>();
        ManualClock clock = ManualClock.frozenAt(Harness.START);
        try (Harness h = new Harness(ControllableCommitStage.paused(), Harness.settings(clock).withLog(log::add))) {
            Client c = h.client();
            c.send(Cmd.ping());
            h.sync();
            clock.advance(500); // less than 1 s beyond the real time that passed: not logged
            c.send(Cmd.ping());
            h.sync();
            assertEquals(List.of(), log);
            clock.advance(10_000); // 10 s forwards while far less real time passed (the test's limit is 30 s)
            c.send(Cmd.ping());
            h.sync();
            assertEquals(1, log.size(), log.toString());
            assertTrue(log.get(0).contains("jumped forwards"), log.get(0));
        }
    }

    @Test
    void timeNeverDecreasesAndIsTheFloorOfTheReadings() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(Cmd.ping());
            h.sync();
            h.clock.advance(100);
            c.send(Cmd.ping());
            h.sync();
            h.clock.back(50);
            c.send(Cmd.ping());
            h.sync();
            h.clock.advance(70);
            c.send(Cmd.ping());
            h.sync();
            List<Long> times = c.replies().stream().map(Reply::time).toList();
            long s = Harness.START;
            assertEquals(List.of(s, s + 100, s + 100, s + 120), times);
        }
    }
}
