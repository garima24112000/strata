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

    private static Command incr(String key) {
        return new Command.Incr(k(key), 1);
    }

    private static Command mget(String... keys) {
        return new Command.Mget(java.util.Arrays.stream(keys).map(HistoryCheckerTest::k).toList());
    }

    private static Result array(String... values) {
        byte[][] elements = new byte[values.length][];
        for (int i = 0; i < values.length; i++) {
            elements[i] = values[i] == null ? null : values[i].getBytes(StandardCharsets.UTF_8);
        }
        return new Result.Array(elements);
    }

    @Test
    void aValidHistoryWithCountersAndMgetPasses() {
        List<Op> ops = List.of(
                new Op(0, 0, setPx("n", "5", 100_000), Result.OK, 1, 1, 1_000),
                new Op(0, 1, incr("n"), new Result.Int(6), 2, 2, 1_000),
                new Op(1, 0, pttl("n"), new Result.Int(99_990), 0, 2, 1_010), // the TTL is kept
                new Op(1, 1, mget("n", "x", "n"), array("6", null, "6"), 0, 2, 1_010),
                new Op(1, 2, set("s", "abc"), Result.OK, 3, 3, 1_010),
                new Op(1, 3, incr("s"), new Result.Err("ERR value is not an integer or out of range"), 0, 3, 1_010),
                new Op(1, 4, set("m", Long.toString(Long.MAX_VALUE)), Result.OK, 4, 4, 1_010),
                new Op(1, 5, incr("m"), new Result.Err("ERR increment or decrement would overflow"), 0, 4, 1_010),
                new Op(1, 6, incr("absent"), new Result.Int(1), 5, 5, 1_010));
        assertEquals(List.of(), HistoryChecker.check(ops, 0));
    }

    /** ADR-009, section 11: a counter's result must come from the value at its own position. */
    @Test
    void anIncrComputedFromAValueAtAnotherPositionIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("n", "5"), Result.OK, 1, 1),
                new Op(1, 0, set("n", "10"), Result.OK, 2, 2),
                new Op(0, 1, incr("n"), new Result.Int(6), 3, 3)); // computed from 5, at position 1
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Int[value=6]") && problems.get(0).contains("Int[value=11]"), problems.get(0));
    }

    @Test
    void aCounterErrorWithASeqAndASuccessWithoutOneAreCaught() {
        List<String> withSeq = HistoryChecker.check(List.of(
                new Op(0, 0, set("s", "abc"), Result.OK, 1, 1),
                new Op(0, 1, incr("s"), new Result.Err("ERR value is not an integer or out of range"), 2, 2)), 0);
        assertTrue(withSeq.stream().anyMatch(p -> p.contains("changes nothing")), withSeq.toString());
        List<String> withoutSeq = HistoryChecker.check(List.of(
                new Op(0, 0, incr("n"), new Result.Int(1), 0, 0)), 0);
        assertEquals(1, withoutSeq.size(), withoutSeq.toString());
    }

    /**
     * ADR-009, section 11: an MGET is one read at one (p, t). Two writes to two keys, and an MGET
     * that shows the second key's new value with the first key's old one: no single position has that.
     */
    @Test
    void anMgetMixingValuesFromTwoPositionsIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("a", "1"), Result.OK, 1, 1),
                new Op(0, 1, set("b", "1"), Result.OK, 2, 2),
                new Op(0, 2, set("a", "2"), Result.OK, 3, 3),
                new Op(0, 3, set("b", "2"), Result.OK, 4, 4),
                new Op(1, 0, mget("a", "b"), array("1", "2"), 0, 4));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("MGET"), problems.get(0));
    }

    @Test
    void anMgetThatShowsAnExpiredValueIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, setPx("a", "1", 10), Result.OK, 1, 1, 1_000),
                new Op(1, 0, mget("a"), array("1"), 0, 1, 1_011));
        assertEquals(1, HistoryChecker.check(ops, 0).size());
    }

    @Test
    void aGapInSeqsIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), Result.OK, 3, 3));
        assertEquals(List.of("seqs are not exactly 1..3: [1, 3]"), HistoryChecker.check(ops, 0));
    }

    private static Command mset(String... kv) {
        List<Command.Mset.Pair> pairs = new java.util.ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            pairs.add(new Command.Mset.Pair(k(kv[i]), kv[i + 1].getBytes(StandardCharsets.UTF_8)));
        }
        return new Command.Mset(pairs);
    }

    /** ADR-009, section 11: MSET has one seq, all its keys change at it, and a repeated key keeps its last value. */
    @Test
    void aValidHistoryWithMsetPasses() {
        List<Op> ops = List.of(
                new Op(0, 0, setPx("a", "0", 100_000), Result.OK, 1, 1, 1_000),
                new Op(0, 1, mset("a", "1", "b", "1", "a", "2"), Result.OK, 2, 2, 1_000),
                new Op(1, 0, mget("a", "b"), array("2", "1"), 0, 2, 1_000),
                new Op(1, 1, pttl("a"), new Result.Int(-1), 0, 2, 1_000), // MSET clears the TTL
                new Op(0, 2, mset("a", "3", "b", "3"),
                        new Result.Err("UNCERTAIN persistence failed at seq 3; the outcome of this write is unknown"), 3, 3, 1_000),
                new Op(1, 2, mget("b", "a"), new Result.Err("UNCERTAIN persistence failed at seq 3; this reply depended on a write at or after it"), 0, 3, 1_000),
                new Op(1, 3, mget("a", "b"), array("2", "1"), 0, 3, 1_000), // read-only: state at F - 1
                new Op(0, 3, mset("c", "1"), new Result.Err("READONLY persistence failed at seq 3; no writes are accepted until restart"), 0, 3, 1_000));
        assertEquals(List.of(), HistoryChecker.check(ops, 3));
    }

    /** ADR-009, section 11: an MGET with one key's new MSET value and another key's old one. */
    @Test
    void anMgetWithMixedOldAndNewMsetValuesIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, mset("a", "old", "b", "old"), Result.OK, 1, 1),
                new Op(0, 1, mset("a", "new", "b", "new"), Result.OK, 2, 2),
                new Op(1, 0, mget("a", "b"), array("new", "old"), 0, 2));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("MGET"), problems.get(0));
        List<String> firstValue = HistoryChecker.check(List.of(
                new Op(0, 0, mset("a", "1", "a", "2"), Result.OK, 1, 1),
                new Op(1, 0, get("a"), bulk("1"), 0, 1)), 0);
        assertEquals(1, firstValue.size(), "a repeated key keeps its last value: " + firstValue);
        List<String> noSeq = HistoryChecker.check(List.of(
                new Op(0, 0, mset("a", "1"), Result.OK, 0, 0)), 0);
        assertEquals(1, noSeq.size(), "an MSET always gets a seq: " + noSeq);
    }

    // ---- lists (ADR-010)

    private static Command rpush(String key, String... elements) {
        byte[][] e = java.util.Arrays.stream(elements).map(s -> s.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
        return new Command.Push(k(key), false, e);
    }

    private static Command lpop(String key) {
        return new Command.Pop(k(key), true, Command.Pop.NO_COUNT);
    }

    private static Command lrange(String key) {
        return new Command.ListRange(k(key), 0, -1);
    }

    private static Result elements(String... elements) {
        return new Result.Array(java.util.Arrays.stream(elements).map(s -> s.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new));
    }

    @Test
    void aValidHistoryOfListsPasses() {
        List<Op> ops = List.of(
                new Op(0, 0, rpush("l", "a", "b", "c"), new Result.Int(3), 1, 1),
                new Op(1, 0, lrange("l"), elements("a", "b", "c"), 0, 1),
                new Op(1, 1, lpop("l"), bulk("a"), 2, 2),
                new Op(1, 2, new Command.Pop(k("l"), false, 5), elements("c", "b"), 3, 3),
                new Op(1, 3, lpop("l"), Result.NIL, 0, 3),
                new Op(1, 4, new Command.Pop(k("l"), false, 5), Result.NIL_ARRAY, 0, 3),
                new Op(1, 5, new Command.ListLength(k("l")), new Result.Int(0), 0, 3),
                new Op(0, 1, set("l", "s"), Result.OK, 4, 4),
                new Op(0, 2, lpop("l"), HistoryChecker.WRONG_TYPE, 0, 4));
        assertEquals(List.of(), HistoryChecker.check(ops, 0));
    }

    /** Two clients receive the same element: caught by the states and by the count over the history. */
    @Test
    void anElementPoppedTwiceIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, rpush("l", "a", "b", "c"), new Result.Int(3), 1, 1),
                new Op(0, 1, lpop("l"), bulk("a"), 2, 2),
                new Op(1, 0, lpop("l"), bulk("a"), 3, 3));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Bulk[a], expected one of [Bulk[b]]"), problems.toString());
        assertTrue(problems.get(1).contains("popped more often than it was pushed"), problems.toString());
    }

    @Test
    void anLrangeMissingAMiddleElementIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, rpush("l", "a", "b", "c"), new Result.Int(3), 1, 1),
                new Op(1, 0, lrange("l"), elements("a", "c"), 0, 1));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("LRANGE"), problems.toString());
    }

    /** G-2: the error is judged like any read of the value it is about. */
    @Test
    void aWrongTypeThatMatchesNoStateIsCaught() {
        List<Op> never = List.of(
                new Op(0, 0, set("k", "v"), Result.OK, 1, 1),
                new Op(1, 0, get("k"), HistoryChecker.WRONG_TYPE, 0, 1));
        List<String> problems = HistoryChecker.check(never, 0);
        assertEquals(1, problems.size(), problems.toString());
        // The list it is about was written at the failure point: only UNCERTAIN or the string is legal.
        List<Op> failed = List.of(
                new Op(0, 0, new Command.Del(List.of(k("x"))), new Result.Int(0), 0, 0),
                new Op(0, 1, set("s", "v"), Result.OK, 1, 1),
                new Op(0, 2, rpush("l", "a"), UNCERTAIN_W, 2, 2),
                new Op(1, 0, get("l"), HistoryChecker.WRONG_TYPE, 0, 2),
                new Op(1, 1, get("l"), UNCERTAIN_D, 0, 2));
        problems = HistoryChecker.check(failed, 2);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Err"), problems.toString());
    }

    // ---- hashes (ADR-010)

    private static Command hset(String key, String... fieldsAndValues) {
        Key[] fields = new Key[fieldsAndValues.length / 2];
        byte[][] values = new byte[fields.length][];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = k(fieldsAndValues[2 * i]);
            values[i] = fieldsAndValues[2 * i + 1].getBytes(StandardCharsets.UTF_8);
        }
        return new Command.HashSet(k(key), fields, values);
    }

    private static Command hdel(String key, String... fields) {
        return new Command.HashDelete(k(key), java.util.Arrays.stream(fields).map(HistoryCheckerTest::k).toList());
    }

    private static Command hgetall(String key) {
        return new Command.HashGetAll(k(key));
    }

    /** ADR-010's timeline (c), with the pairs in any order, then the hash emptied and replaced. */
    @Test
    void aValidHistoryOfHashesPasses() {
        List<Op> ops = List.of(
                new Op(0, 0, hset("h", "f", "1", "g", "2"), new Result.Int(2), 1, 1),
                new Op(1, 0, hgetall("h"), elements("g", "2", "f", "1"), 0, 1),
                new Op(0, 1, hset("h", "f", "9", "i", "3"), new Result.Int(1), 2, 2),
                new Op(0, 2, hdel("h", "g", "g", "none"), new Result.Int(1), 3, 3),
                new Op(1, 1, hgetall("h"), elements("i", "3", "f", "9"), 0, 3),
                new Op(1, 2, new Command.HashGet(k("h"), k("f")), bulk("9"), 0, 3),
                new Op(1, 3, new Command.HashGet(k("h"), k("g")), Result.NIL, 0, 3),
                new Op(1, 4, new Command.HashLength(k("h")), new Result.Int(2), 0, 3),
                new Op(1, 5, hdel("h", "g"), new Result.Int(0), 0, 3),
                new Op(1, 6, lpop("h"), HistoryChecker.WRONG_TYPE, 0, 3),
                new Op(0, 3, hdel("h", "f", "i"), new Result.Int(2), 4, 4),
                new Op(1, 7, hgetall("h"), elements(), 0, 4),
                new Op(0, 4, rpush("h", "a"), new Result.Int(1), 5, 5),
                new Op(1, 8, hset("h", "f", "1"), HistoryChecker.WRONG_TYPE, 0, 5));
        assertEquals(List.of(), HistoryChecker.check(ops, 0));
    }

    /** Each reply is wrong in one way: two positions mixed, a field missing, one given twice, a wrong value. */
    @Test
    void anHgetallThatMatchesNoSinglePositionIsCaught() {
        for (Result wrong : List.of(elements("f", "9", "g", "2"), elements("f", "9"), elements("f", "9", "f", "9", "i", "3"),
                elements("f", "1", "i", "3"), elements("f", "9", "i", "3", "g", "2"), elements("f", "9", "i"))) {
            List<Op> ops = List.of(
                    new Op(0, 0, hset("h", "f", "1", "g", "2"), new Result.Int(2), 1, 1),
                    new Op(0, 1, hset("h", "f", "9", "i", "3"), new Result.Int(1), 2, 2),
                    new Op(0, 2, hdel("h", "g"), new Result.Int(1), 3, 3),
                    new Op(1, 0, hgetall("h"), wrong, 0, 3));
            List<String> problems = HistoryChecker.check(ops, 0);
            assertEquals(1, problems.size(), wrong + ": " + problems);
            assertTrue(problems.get(0).contains("HGETALL"), problems.toString());
        }
    }

    @Test
    void wrongFieldCountsAndSeqsAreCaught() {
        Op first = new Op(0, 0, hset("h", "f", "1", "g", "2"), new Result.Int(2), 1, 1);
        for (Op wrong : List.of(
                new Op(0, 1, hset("h", "f", "9", "i", "3"), new Result.Int(2), 2, 2), // pairs, not new fields
                new Op(0, 1, hdel("h", "f", "f"), new Result.Int(2), 2, 2),           // a repeated field counted twice
                new Op(0, 1, hdel("h", "none"), new Result.Int(0), 2, 2),             // a seq for no change
                new Op(0, 1, hdel("h", "f"), new Result.Int(0), 0, 1),                // a present field not removed
                new Op(0, 1, hset("h", "f", "1"), new Result.Int(0), 0, 1))) {        // HSET always gets a seq
            List<String> problems = HistoryChecker.check(List.of(first, wrong), 0);
            assertEquals(1, problems.size(), wrong + ": " + problems);
        }
    }

    /** A hash changed at or after the failure point: never its new fields. */
    @Test
    void aFieldFromAFailedWriteIsCaught() {
        Op first = new Op(0, 0, hset("h", "f", "1"), new Result.Int(1), 1, 1);
        Op failed = new Op(0, 1, hset("h", "g", "2"), UNCERTAIN_W, 2, 2);
        assertEquals(List.of(), HistoryChecker.check(List.of(first, failed, new Op(1, 0, hgetall("h"), UNCERTAIN_D, 0, 2),
                new Op(1, 1, hgetall("h"), elements("f", "1"), 0, 2)), 2));
        assertEquals(1, HistoryChecker.check(List.of(first, failed, new Op(1, 0, hgetall("h"), elements("f", "1", "g", "2"), 0, 2)),
                2).size());
    }

    /** A DBSIZE lies between the live keys and the live plus expired keys at its position. */
    @Test
    void aDbsizeOutsideItsRangeIsCaught() {
        List<Op> writes = List.of(
                new Op(0, 0, set("a", "1"), Result.OK, 1, 1, 1_000),
                new Op(0, 1, setPx("b", "1", 10), Result.OK, 2, 2, 1_000),
                new Op(0, 2, set("c", "1"), Result.OK, 3, 3, 1_000),
                new Op(0, 3, new Command.Del(List.of(k("a"), k("b"))), new Result.Int(1), 4, 4, 1_020)); // b had expired
        for (long n = 0; n <= 5; n++) {
            List<Op> ops = new java.util.ArrayList<>(writes);
            ops.add(new Op(1, 0, new Command.DbSize(), new Result.Int(n), 0, 3, 1_005));
            ops.add(new Op(1, 1, new Command.DbSize(), new Result.Int(Math.min(n, 2)), 0, 4, 1_020)); // c, and b until it is removed
            int expected = (n == 3 ? 0 : 1) + (n >= 1 ? 0 : 1);
            List<String> problems = HistoryChecker.check(ops, 0);
            assertEquals(expected, problems.size(), n + ": " + problems);
        }
    }

    /** After the failure point: uncertain, or the count of the committed keys; never a key of a failed write. */
    @Test
    void aDbsizeThatCountsAFailedWriteIsCaught() {
        Op first = new Op(0, 0, set("a", "1"), Result.OK, 1, 1);
        Op failed = new Op(0, 1, set("b", "1"), UNCERTAIN_W, 2, 2);
        assertEquals(List.of(), HistoryChecker.check(List.of(first, failed, new Op(1, 0, new Command.DbSize(), UNCERTAIN_D, 0, 2),
                new Op(1, 1, new Command.DbSize(), new Result.Int(1), 0, 2)), 2));
        assertEquals(1, HistoryChecker.check(List.of(first, failed, new Op(1, 0, new Command.DbSize(), new Result.Int(2), 0, 2)),
                2).size());
    }

    private static Op info(long position, long commit, long pending, long failed, String keyspace) {
        return new Op(1, 0, new Command.Info(java.util.Set.of()), bulk("# Persistence\r\nlast_assigned_seq:" + position
                + "\r\ncommit_point:" + commit + "\r\npending_writes:" + pending + "\r\nread_only:" + (failed == 0 ? 0 : 1)
                + "\r\nfailed_from_seq:" + failed + "\r\n\r\n# Keyspace\r\n" + keyspace), 0, position);
    }

    /** INFO shows the keys at its commit point, not at its position. */
    @Test
    void anInfoThatShowsPendingStateIsCaught() {
        List<Op> writes = List.of(
                new Op(0, 0, set("a", "1"), Result.OK, 1, 1),
                new Op(0, 1, set("b", "1"), UNCERTAIN_W, 2, 2));
        for (Op right : List.of(info(2, 1, 1, 0, "db0:keys=1,expires=0\r\n"), info(2, 0, 2, 0, ""),
                info(2, 1, 0, 2, "db0:keys=1,expires=0\r\n"))) {
            assertEquals(List.of(), HistoryChecker.check(List.of(writes.get(0), writes.get(1), right), 2));
        }
        for (Op wrong : List.of(
                info(2, 1, 1, 0, "db0:keys=2,expires=0\r\n"), // counts the pending key
                info(2, 1, 0, 0, "db0:keys=1,expires=0\r\n"), // hides the pending write
                info(1, 1, 1, 0, "db0:keys=1,expires=0\r\n"), // a pending write that is not there
                info(2, 2, 0, 0, "db0:keys=2,expires=0\r\n"), // a commit point past the failure
                info(2, 0, 0, 2, ""))) {                      // read-only, but the commit point is not F - 1
            List<String> problems = HistoryChecker.check(List.of(writes.get(0), writes.get(1), wrong), 2);
            assertEquals(1, problems.size(), wrong + ": " + problems);
        }
    }
}
