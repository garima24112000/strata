package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.decr;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.incr;
import static io.github.garima24112000.strata.engine.Cmd.incrby;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.notAnInteger;
import static io.github.garima24112000.strata.engine.Cmd.overflow;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.readOnly;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 6: {@code INCR}, {@code DECR}, {@code INCRBY}. */
class CounterTest {
    static final long MAX = Long.MAX_VALUE;
    static final long MIN = Long.MIN_VALUE;

    /** Sends each command, then commits everything; returns the client's results. */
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

    /** Absent keys count as 0; the result is stored as its decimal digits, with no expiry. */
    @Test
    void anAbsentKeyCountsAsZero() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(1), integer(-1), integer(7), bulk("1"), bulk("-1"), bulk("7"), integer(-1)),
                    run(h, incr("a"), decr("b"), incrby("c", 7), get("a"), get("b"), get("c"), ttl("a")));
            assertEquals(Expiry.NONE, h.committedEntry("a").at());
        }
    }

    @Test
    void theReplyIsTheNewValueAndGetReturnsItsDigits() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(6), integer(5), integer(-5), integer(MIN), bulk("-9223372036854775808")),
                    run(h, set("n", "5"), incr("n"), decr("n"), incrby("n", -10), incrby("n", MIN + 5), get("n")));
        }
    }

    @Test
    void incrementsThatOverflowFailAndChangeNothing() {
        try (Harness h = new Harness()) {
            List<Result> r = run(h,
                    set("max", Long.toString(MAX)), incr("max"), incrby("max", 1), incrby("max", MAX), get("max"),
                    set("min", Long.toString(MIN)), decr("min"), incrby("min", -1), incrby("min", MIN), get("min"),
                    set("m1", "-1"), incrby("m1", MIN), get("m1"),
                    set("one", "1"), incrby("one", MAX), get("one"));
            assertEquals(List.of(
                    Result.OK, overflow(), overflow(), overflow(), bulk(Long.toString(MAX)),
                    Result.OK, overflow(), overflow(), overflow(), bulk(Long.toString(MIN)),
                    Result.OK, overflow(), bulk("-1"),
                    Result.OK, overflow(), bulk("1")), r);
            assertEquals(4, h.lastAssigned(), "a failed increment gets no seq");
            assertEquals(4, h.submitted().size(), "and no record");
            // At the ends, but not past them.
            assertEquals(List.of(integer(MIN), integer(MAX), integer(MAX - 1), integer(MIN + 1)),
                    run(h, incrby("z", MIN), incrby("y", MAX), decr("max"), incr("min")));
        }
    }

    @Test
    void incrbyZeroByTheSmallestIntegerIsTheSmallestInteger() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(MIN), integer(MIN)), run(h, set("z", "0"), incrby("z", MIN), incrby("absent", MIN)));
        }
    }

    @Test
    void aValueThatIsNotAStrictIntegerFailsAndChangesNothing() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, notAnInteger(), notAnInteger(), notAnInteger(), bulk("12345678901234567890123"),
                    Result.OK, notAnInteger(), bulk("abc")),
                    run(h, set("long", "12345678901234567890123"), incr("long"), decr("long"), incrby("long", 0), get("long"),
                            set("s", "abc"), incrby("s", 1), get("s")));
            assertEquals(2, h.lastAssigned());
        }
    }

    /** Section 2c: the error is a fact about the value it read, so it waits for that value's write. */
    @Test
    void incrErrorOnAPendingValueDependsOnIt() {
        for (Command failing : List.of(incr("k"), incrby("k", MAX))) {
            String value = failing.equals(incr("k")) ? "abc" : "1";
            try (Harness h = new Harness()) {
                h.commitInitial("k", "5", 10);
                Client a = h.client();
                a.send(set("k", value)); // seq 11, pending
                Client b = h.client();
                b.send(failing);
                h.sync();
                assertEquals(List.of(), b.results(), "the error waits for seq 11");
                assertEquals(11, h.lastAssigned(), "and gets no seq");
                h.stage.releaseThrough(11);
                h.sync();
                assertEquals(List.of(failing.equals(incr("k")) ? notAnInteger() : overflow()), b.results());
            }
            try (Harness h = new Harness()) {
                h.commitInitial("k", "5", 10);
                Client a = h.client();
                a.send(set("k", value));
                Client b = h.client();
                b.send(failing);
                h.sync();
                h.stage.failNow();
                b.send(get("k"));
                h.sync();
                assertEquals(List.of(uncertainWrite(11)), a.results());
                assertEquals(List.of(uncertainDependent(11), bulk("5")), b.results(),
                        "after the failure, 5 was the value all along: the error may not have been sent");
            }
        }
    }

    @Test
    void incrKeepsTheTtl() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.OK, integer(6), integer(100_000), integer(-4), integer(100), bulk("-4")),
                    run(h, setPx("n", "5", 100_000), incr("n"), pttl("n"), incrby("n", -10), ttl("n"), get("n")));
            List<CommitRecord> records = h.submitted();
            Effect.Put put = (Effect.Put) records.get(1).effects().get(0);
            assertEquals(Harness.START + 100_000, put.at(), "the record carries the old absolute expiry");
            assertEquals(Harness.START + 100_000, h.committedEntry("n").at());
        }
    }

    @Test
    void incrOfAnExpiredKeyStartsAtZeroWithoutTtl() {
        try (Harness h = new Harness()) {
            run(h, setPx("n", "5", 10));
            h.clock.advance(11);
            assertEquals(List.of(integer(1), integer(-1), bulk("1")), run(h, incr("n"), ttl("n"), get("n")));
            Effect.Put put = (Effect.Put) h.submitted().get(1).effects().get(0);
            assertEquals(Expiry.NONE, put.at());
        }
        // The same with the expired value still pending.
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(setPx("n", "5", 10)); // seq 1, pending
            h.sync();
            h.clock.advance(11);
            Client b = h.client();
            b.send(incr("n"), ttl("n"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(1), integer(-1)), b.results());
        }
    }

    @Test
    void readOnlyRejectsCounters() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("k", "1"));
            h.sync();
            h.stage.failNow();
            Client b = h.client();
            b.send(incr("k"), decr("k"), incrby("k", 5), get("k"));
            h.sync();
            assertEquals(List.of(readOnly(1), readOnly(1), readOnly(1), Result.NIL), b.results());
        }
    }

    /** ADR-009, section 6: what a counter stages never exceeds its most staged bytes, which its credit covers. */
    @Test
    void aCounterStagesAtMostItsMostStagedBytes() {
        try (Harness h = new Harness()) {
            Command widest = incrby("k", MIN + 1);
            run(h, setPx("k", "-1", 100_000), widest);
            CommitRecord record = h.submitted().get(1);
            assertEquals(WriteCharge.PER_WRITE + WriteCharge.PER_KEY + 1 + 20 + 8, record.bytes(), "the fixed charge, key, 20 characters, and the expiry kept");
            assertEquals(record.bytes(), widest.mostStagedBytes());
        }
    }
}
