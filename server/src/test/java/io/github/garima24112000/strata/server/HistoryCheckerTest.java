package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The checker accepts valid histories and rejects the mistakes it exists to catch. */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class HistoryCheckerTest {
    private static Key k(String s) {
        return Key.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private static Command set(String key, String value) {
        return new Command.Set(k(key), value.getBytes(StandardCharsets.UTF_8));
    }

    private static Command get(String key) {
        return new Command.Get(k(key));
    }

    private static Result bulk(String v) {
        return new Result.Bulk(v.getBytes(StandardCharsets.UTF_8));
    }

    private static final Result UNCERTAIN_W = new Result.Err("UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown");
    private static final Result UNCERTAIN_D = new Result.Err("UNCERTAIN persistence failed at seq 2; this reply depended on a write at or after it");

    @Test
    void aValidHistoryWithAFailurePasses() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), UNCERTAIN_W, 2, 2),
                new Op(1, 0, get("k"), UNCERTAIN_D, 0, 2),
                new Op(1, 1, get("k"), bulk("v1"), 0, 2), // read-only mode: state at F - 1
                new Op(1, 2, new Command.Del(List.of(k("k"))),
                        new Result.Err("READONLY persistence failed at seq 2; no writes are accepted until restart"), 0, 2));
        assertEquals(List.of(), HistoryChecker.check(ops, 2));
    }

    @Test
    void aValueWrittenAtOrAfterTheFailureIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), UNCERTAIN_W, 2, 2),
                new Op(1, 0, get("k"), bulk("v2"), 0, 2));
        List<String> problems = HistoryChecker.check(ops, 2);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Bulk[v2]"), problems.get(0));
    }

    @Test
    void aStaleReadAndAPositionGoingBackAreCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), Result.OK, 2, 2),
                new Op(1, 0, get("k"), bulk("v1"), 0, 2),
                new Op(1, 1, get("k"), bulk("v1"), 0, 1));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Bulk[v1], expected one of [Bulk[v2]]"), problems.toString());
        assertTrue(problems.get(1).contains("position went back"), problems.toString());
    }

    private static Command setPx(String key, String value, long ms) {
        return new Command.Set(k(key), value.getBytes(StandardCharsets.UTF_8), Command.Condition.ALWAYS, ms,
                Command.TimeUnit.MILLISECONDS);
    }

    private static Command setNx(String key, String value) {
        return new Command.Set(k(key), value.getBytes(StandardCharsets.UTF_8), Command.Condition.NX, 0,
                Command.TimeUnit.MILLISECONDS);
    }

    private static Command pttl(String key) {
        return new Command.Ttl(k(key), Command.TimeUnit.MILLISECONDS);
    }

    /** ADR-009, section 11: a write resolves its relative time with its own time; reads are judged at theirs. */
    @Test
    void aValidHistoryWithExpiryPasses() {
        List<Op> ops = List.of(
                new Op(0, 0, setPx("k", "v", 10), Result.OK, 1, 1, 1_000), // at = 1,010
                new Op(1, 0, get("k"), bulk("v"), 0, 1, 1_005),
                new Op(1, 1, pttl("k"), new Result.Int(0), 0, 1, 1_010), // live in its last millisecond
                new Op(1, 2, get("k"), Result.NIL, 0, 1, 1_011),
                new Op(1, 3, setNx("k", "w"), Result.OK, 2, 2, 1_011), // k has expired, so NX sets
                new Op(1, 4, pttl("k"), new Result.Int(-1), 0, 2, 1_011));
        assertEquals(List.of(), HistoryChecker.check(ops, 0));
    }

    /** Section 11: an absence produced by a write at or after F is as forbidden as its value. */
    @Test
    void aNilFromAnExpiredWriteAtOrAfterTheFailureIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1, 1_000),
                new Op(0, 1, setPx("k", "v2", 10), UNCERTAIN_W, 2, 2, 1_000),
                new Op(1, 0, get("k"), Result.NIL, 0, 2, 1_020));
        List<String> problems = HistoryChecker.check(ops, 2);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Nil"), problems.get(0));
    }

    /** Section 11: in execution order, times never decrease (on one client, and across positions). */
    @Test
    void timesThatDecreaseAreCaught() {
        List<Op> onOneClient = List.of(
                new Op(0, 0, get("k"), Result.NIL, 0, 0, 2_000),
                new Op(0, 1, get("k"), Result.NIL, 0, 0, 1_000));
        List<String> problems = HistoryChecker.check(onOneClient, 0);
        assertTrue(problems.stream().anyMatch(p -> p.contains("time went back")), problems.toString());
        List<Op> acrossPositions = List.of(
                new Op(0, 0, get("k"), Result.NIL, 0, 0, 2_000), // executed before the write at position 1
                new Op(1, 0, set("k", "v"), Result.OK, 1, 1, 1_000));
        problems = HistoryChecker.check(acrossPositions, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("the time of a command that executed earlier"), problems.get(0));
    }

    /** A write that got a seq must change something at its (p, t): here NX on a live key. */
    @Test
    void aSeqForAWriteThatChangesNothingIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1, 1_000),
                new Op(0, 1, setNx("k", "v2"), Result.OK, 2, 2, 1_000));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("NX on a live key"), problems.get(0));
    }

    @Test
    void aGapInSeqsIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), Result.OK, 3, 3));
        assertEquals(List.of("seqs are not exactly 1..3: [1, 3]"), HistoryChecker.check(ops, 0));
    }
}
