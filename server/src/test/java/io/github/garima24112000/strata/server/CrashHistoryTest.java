package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Effect;
import io.github.garima24112000.strata.engine.Expiry;
import io.github.garima24112000.strata.engine.HashHeader;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.ListHeader;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.CrashHistory.Outcome;
import io.github.garima24112000.strata.server.CrashHistory.Unanswered;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The crash harness finds what it is there to find: histories made by hand, right ones and wrong ones. */
@Tag("layer-independent") // starts no server
class CrashHistoryTest {
    private static final long T = 1_000;

    private static Command command(String line) {
        return CommandCodec.decode(ArrayValue.of(Stream.of(line.split(" ")).map(a -> (RespValue) BulkString.ofAscii(a)).toList()));
    }

    private static Op write(int client, long seq, String line, Result received) {
        return new Op(client, (int) seq, command(line), received, seq, seq, T + seq);
    }

    private static Op get(long position, String key, String value) {
        return new Op(99, 1, command("GET " + key), value == null ? Result.NIL : new Result.Bulk(value.getBytes(StandardCharsets.US_ASCII)),
                0, position, T + 100);
    }

    private static List<Unanswered> unanswered(int client, String... lines) {
        return IntStream.range(0, lines.length).mapToObj(i -> new Unanswered(client, 50 + i, command(lines[i]))).toList();
    }

    private static Map<Long, Long> times(long through) {
        TreeMap<Long, Long> times = new TreeMap<>();
        for (long seq = 1; seq <= through; seq++) {
            times.put(seq, T + seq);
        }
        return times;
    }

    private static Outcome explain(List<Op> answered, List<List<Unanswered>> unanswered, long through, Op... after) {
        return CrashHistory.explain(State.EMPTY, answered, unanswered, through, times(through), null, List.of(after));
    }

    private static void assertProblem(String expected, Outcome outcome) {
        assertTrue(outcome.problems().stream().anyMatch(p -> p.contains(expected)), expected + " in " + outcome.problems());
    }

    private static final List<Op> TWO = List.of(write(1, 1, "SET a 1", Result.OK), write(2, 2, "MSET a 2 b 2", Result.OK));

    @Test
    void aCompleteHistoryFits() {
        Outcome outcome = explain(TWO, List.of(), 2, get(2, "a", "2"), get(2, "b", "2"));
        assertEquals(List.of(), outcome.problems());
        assertEquals(2, outcome.end().seq());
        assertEquals(0, outcome.found());
    }

    @Test
    void aLostAcknowledgedWriteIsFound() {
        assertProblem("acknowledged, but the log ends at seq 1", explain(TWO, List.of(), 1, get(1, "a", "1")));
        // Its reply was released, and the client was gone before it came.
        List<Op> notReceived = List.of(TWO.get(0), write(2, 2, "MSET a 2 b 2", null));
        assertProblem("acknowledged, but the log ends at seq 1", explain(notReceived, List.of(), 1, get(1, "a", "1")));
    }

    @Test
    void halfAnMsetIsFound() {
        assertProblem("received Nil", explain(TWO, List.of(), 2, get(2, "a", "2"), get(2, "b", null)));
        assertProblem("expected one of", explain(TWO.subList(0, 1), List.of(unanswered(2, "MSET a 2 b 2")), 2,
                get(2, "a", "2"), get(2, "b", null)));
    }

    @Test
    void aWriteWithoutAReplyMayBeThereOrNot() {
        List<List<Unanswered>> sent = List.of(unanswered(2, "GET a", "SET a 2"), unanswered(3, "SET a 3"));
        List<Op> one = TWO.subList(0, 1);
        assertEquals(0, explain(one, sent, 1, get(1, "a", "1")).found());
        assertEquals(List.of(), explain(one, sent, 1, get(1, "a", "1")).problems());
        for (String last : List.of("2", "3")) { // in either order
            Outcome outcome = explain(one, sent, 3, get(3, "a", last));
            assertEquals(List.of(), outcome.problems());
            assertEquals(2, outcome.found());
        }
        assertProblem("expected one of", explain(one, sent, 3, get(3, "a", "1")));
        assertProblem("cannot be explained", explain(one, sent, 4, get(4, "a", "2")));
    }

    /** One client's commands keep their order, and a plain SET is never passed over. */
    @Test
    void aClientsOrderIsKept() {
        List<List<Unanswered>> sent = List.of(unanswered(2, "SET a 2", "DEL nothing", "SET a 3"));
        assertEquals(List.of(), explain(TWO.subList(0, 1), sent, 3, get(3, "a", "3")).problems());
        assertProblem("expected one of", explain(TWO.subList(0, 1), sent, 3, get(3, "a", "2")));
        assertProblem("expected one of", explain(TWO.subList(0, 1), sent, 2, get(2, "a", "3")));
        // A client's reply at seq 2 means that its unanswered commands came later.
        List<Op> answered = List.of(write(2, 2, "SET b 1", Result.OK));
        assertProblem("cannot be explained", explain(answered, List.of(unanswered(2, "SET a 1")), 2));
    }

    @Test
    void aReplyThatDoesNotFitTheOrderIsFound() {
        List<Op> answered = List.of(write(1, 1, "SET n 1", Result.OK), write(1, 3, "INCR n", new Result.Int(11)));
        assertEquals(List.of(), explain(answered, List.of(unanswered(2, "SET n 10")), 3, get(3, "n", "11")).problems());
        assertProblem("expected one of", explain(answered, List.of(unanswered(2, "SET m 10")), 3, get(3, "n", "11")));
    }

    /** A pop whose reply never arrived: found by the harness itself (journal, step 6.3). */
    @Test
    void aPopWithoutAReplyIsNotCounted() {
        Outcome outcome = explain(List.of(write(1, 1, "RPUSH l x y", new Result.Int(2))), List.of(unanswered(2, "LPOP l")), 2);
        assertEquals(List.of(), outcome.problems());
        assertEquals(1, outcome.found());
        assertEquals(List.of(), HistoryChecker.check(outcome.ops(), 0));
    }

    @Test
    void timesThatGoBackOrDifferFromTheLogAreFound() {
        TreeMap<Long, Long> times = new TreeMap<>(times(2));
        times.put(2L, T);
        assertProblem("record times go back at seq 2", CrashHistory.explain(State.EMPTY, TWO.subList(0, 1), List.of(unanswered(2, "SET a 2")),
                2, times, null, List.of()));
        times.put(2L, T + 50);
        assertProblem("the log's record has the time", CrashHistory.explain(State.EMPTY, TWO, List.of(), 2, times, null, List.of()));
    }

    /** An expiry in the log is judged with the time of its write: PTTL after the restart. */
    @Test
    void aWrongExpiryIsFound() {
        List<Op> answered = List.of(write(1, 1, "SET a 1 PX 5000", Result.OK));
        for (long left : new long[] {4_901, 4_902}) {
            Op pttl = new Op(99, 1, command("PTTL a"), new Result.Int(left), 0, 1, T + 100);
            assertEquals(left == 4_901, explain(answered, List.of(), 1, pttl).problems().isEmpty(), "PTTL " + left);
        }
    }

    // ---- the log's records

    private static Key key(String name) {
        return Key.of(bytes(name));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[][] all(String... values) {
        return Stream.of(values).map(CrashHistoryTest::bytes).toArray(byte[][]::new);
    }

    private static Effect put(String key, String value) {
        return new Effect.Put(key(key), bytes(value), Expiry.NONE);
    }

    /** With the log's records, one for each seq from 1 on. */
    private static Outcome explain(List<Op> answered, List<List<Unanswered>> unanswered, List<List<Effect>> records, Op... after) {
        TreeMap<Long, List<Effect>> effects = new TreeMap<>();
        records.forEach(record -> effects.put(effects.size() + 1L, record));
        return CrashHistory.explain(State.EMPTY, answered, unanswered, records.size(), times(records.size()), effects, List.of(after));
    }

    private static final List<Op> B_IS_THERE = List.of(write(1, 1, "SET b 1", Result.OK));
    private static final List<List<Unanswered>> TWO_WAYS = List.of(unanswered(106, "PEXPIRE b 95"), unanswered(107, "DEL b b"));

    /**
     * Found by the harness itself (journal, step 8.8). Both commands explain that b is gone when it is read, 98 ms later. The harness
     * took the first, and then blamed the tables, which rightly held the second.
     */
    @Test
    void theLogsRecordChoosesBetweenTwoCommandsThatBothFit() {
        Op gone = get(2, "b", null);
        for (int first = 0; first < 2; first++) { // whichever client comes first
            List<List<Unanswered>> sent = List.of(TWO_WAYS.get(first), TWO_WAYS.get(1 - first));
            Outcome deleted = explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), List.of(new Effect.Delete(key("b")))), gone);
            assertEquals(List.of(), deleted.problems());
            assertEquals(List.of(1, 99, 107), deleted.ops().stream().map(Op::client).toList());
            assertEquals("", deleted.end().text());

            Outcome expires = explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), List.of(new Effect.Expire(key("b"), T + 2 + 95))), gone);
            assertEquals(List.of(), expires.problems());
            assertEquals(List.of(1, 99, 106), expires.ops().stream().map(Op::client).toList());
            assertEquals("b@1097=1 ", expires.end().text());
        }
    }

    /** What is read fits a command that was sent, but the log holds something else. */
    @Test
    void aRecordThatNoSentCommandMakesIsFound() {
        Op gone = get(2, "b", null);
        for (Effect wrong : List.of(new Effect.Delete(key("c")), new Effect.Expire(key("b"), T + 2 + 94), put("b", "2"))) {
            assertProblem("seq 2 of 2 cannot be explained", explain(B_IS_THERE, TWO_WAYS, List.of(List.of(put("b", "1")), List.of(wrong)), gone));
        }
        // More or less than one command's effects.
        assertProblem("seq 2 of 2 cannot be explained", explain(B_IS_THERE, TWO_WAYS,
                List.of(List.of(put("b", "1")), List.of(new Effect.Delete(key("b")), new Effect.Delete(key("c")))), gone));
        assertProblem("seq 2 of 2 cannot be explained", explain(B_IS_THERE, TWO_WAYS, List.of(List.of(put("b", "1")), List.of()), gone));
        // Nobody sent anything more.
        assertProblem("seq 2 of 2 cannot be explained", explain(B_IS_THERE, List.of(),
                List.of(List.of(put("b", "1")), List.of(new Effect.Delete(key("b")))), gone));
    }

    /** Nobody read the wrong value, so only the record shows it. */
    @Test
    void aWrongValueInTheLogIsFound() {
        List<List<Unanswered>> sent = List.of(unanswered(2, "SET a 2"));
        assertEquals(List.of(), explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), List.of(put("a", "2")))).problems());
        assertProblem("the log's record is [put a 3 no expiry], and must be [put a 2 no expiry]",
                explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), List.of(put("a", "3")))));
        // An acknowledged write's record too.
        assertProblem("the log's record is [put b 2 no expiry], and must be [put b 1 no expiry]",
                explain(B_IS_THERE, List.of(), List.of(List.of(put("b", "2")))));
    }

    /** A record cannot put a client's commands in an order it did not send them in. */
    @Test
    void theRecordsKeepAClientsOrder() {
        List<List<Unanswered>> sent = List.of(unanswered(2, "SET a 2", "SET c 3"));
        List<Effect> a = List.of(put("a", "2"));
        List<Effect> c = List.of(put("c", "3"));
        assertEquals(List.of(), explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), a, c)).problems());
        assertProblem("seq 2 of 3 cannot be explained", explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), c, a)));
        assertProblem("seq 2 of 2 cannot be explained", explain(B_IS_THERE, sent, List.of(List.of(put("b", "1")), c)));
    }

    /** Which end a pop took from, and which list or hash was changed, shows only in the record. */
    @Test
    void theRecordsOfListsAndHashesMustFitExactly() {
        List<Op> answered = List.of(write(1, 1, "LPUSH l x x x", new Result.Int(3)), write(1, 2, "HSET h f 1 g 2", new Result.Int(2)));
        List<Effect> push = List.of(new Effect.ListWrite(key("l"), new ListHeader(1, -3, 0, Expiry.NONE), -3, all("x", "x", "x")));
        List<Effect> set = List.of(new Effect.HashWrite(key("h"), new HashHeader(2, 2, Expiry.NONE), new Key[] {key("g"), key("f")},
                all("2", "1"), new Key[0]));
        List<List<Unanswered>> pops = List.of(unanswered(2, "LPOP l"), unanswered(3, "RPOP l"));
        for (int client = 2; client <= 3; client++) {
            ListHeader left = client == 2 ? new ListHeader(1, -2, 0, Expiry.NONE) : new ListHeader(1, -3, -1, Expiry.NONE);
            Outcome popped = explain(answered, pops, List.of(push, set, List.of(new Effect.ListWrite(key("l"), left))));
            assertEquals(List.of(), popped.problems());
            assertEquals(client, popped.ops().getLast().client());
        }
        assertProblem("seq 3 of 3 cannot be explained", explain(answered, pops,
                List.of(push, set, List.of(new Effect.ListWrite(key("l"), new ListHeader(2, -2, 0, Expiry.NONE)))))); // another list
        List<List<Unanswered>> removal = List.of(unanswered(2, "HDEL h f nothing"));
        for (String field : List.of("f", "g")) {
            Outcome removed = explain(answered, removal, List.of(push, set, List.of(new Effect.HashWrite(key("h"),
                    new HashHeader(2, 1, Expiry.NONE), new Key[0], new byte[0][], new Key[] {key(field)}))));
            assertEquals(field.equals("f"), removed.problems().isEmpty(), field + ": " + removed.problems());
        }
    }

    // ---- after a power failure

    private static final Result.Err UNCERTAIN = new Result.Err("UNCERTAIN the outcome is unknown: persistence failed at seq 3");
    private static final Result.Err READONLY = new Result.Err("READONLY persistence failed at seq 3");

    private static Entry entry(int client, int index, String line, History.Outcome outcome, long seq, long position, Result reply) {
        return new Entry(client, index, Stream.of(line.split(" ")).map(a -> a.getBytes(StandardCharsets.US_ASCII)).toList(), outcome, seq,
                position, position == Entry.UNKNOWN ? Entry.UNKNOWN : T + position, 0, 0, reply);
    }

    private static Outcome afterPowerFailure(Persistence.Durability level, List<Entry> entries, long through, Op... after) {
        History.End end = new History.End(History.How.KILL, 0, 0, false, 0);
        List<Entry> left = CrashHistory.afterPowerFailure(new History.Start(level, 32L << 20, 0, entries, end), through);
        return CrashHistory.explain(State.EMPTY, new History.Start(level, 32L << 20, 0, left, end), through, times(through), null, List.of(after));
    }

    private static final List<Entry> THREE = List.of(entry(1, 0, "SET a 1", History.Outcome.OK, 1, 1, Result.OK),
            entry(2, 0, "SET a 2", History.Outcome.OK, 2, 2, Result.OK),
            entry(1, 1, "GET a", History.Outcome.OK, 0, 2, new Result.Bulk("2".getBytes(StandardCharsets.US_ASCII))),
            entry(1, 2, "SET b 1", History.Outcome.UNCERTAIN, Entry.UNKNOWN, Entry.UNKNOWN, null));

    @Test
    void aPowerFailureUnderEverysecMayTakeTheLastWrites() {
        Outcome one = afterPowerFailure(Persistence.Durability.EVERYSEC, THREE, 1, get(1, "a", "1"));
        assertEquals(List.of(), one.problems());
        assertEquals(1, one.end().seq());
        // The state must still be the one after the writes that are there, and a client's writes must keep their order.
        assertProblem("GET a", afterPowerFailure(Persistence.Durability.EVERYSEC, THREE, 1, get(1, "a", "2")));
        assertProblem("GET b", afterPowerFailure(Persistence.Durability.EVERYSEC, THREE, 1, get(1, "a", "1"), get(1, "b", "1")));
        assertEquals(List.of(), afterPowerFailure(Persistence.Durability.EVERYSEC, THREE, 3, get(3, "a", "2"), get(3, "b", "1")).problems());
    }

    @Test
    void aPowerFailureUnderAlwaysMayNot() {
        assertProblem("acknowledged, but the log ends at seq 1", afterPowerFailure(Persistence.Durability.ALWAYS, THREE, 1, get(1, "a", "1")));
    }

    @Test
    void afterATornWriteTheUncertainOnesMayBeThere() {
        List<Entry> entries = List.of(THREE.get(0), THREE.get(1), entry(3, 0, "SET a 3", History.Outcome.UNCERTAIN, 3, 3, UNCERTAIN),
                entry(1, 1, "GET b", History.Outcome.OK, 0, 3, Result.NIL), entry(1, 2, "SET c 1", History.Outcome.REJECTED, 0, 3, READONLY));
        for (Persistence.Durability level : List.of(Persistence.Durability.ALWAYS, Persistence.Durability.EVERYSEC)) {
            assertEquals(List.of(), afterPowerFailure(level, entries, 2, get(2, "a", "2")).problems());
            assertEquals(List.of(), afterPowerFailure(level, entries, 3, get(3, "a", "3")).problems());
            assertProblem("GET c", afterPowerFailure(level, entries, 3, get(3, "a", "3"), get(3, "c", "1"))); // it was refused
        }
        assertProblem("acknowledged, but the log ends at seq 1", afterPowerFailure(Persistence.Durability.ALWAYS, entries, 1, get(1, "a", "1")));
    }
}
