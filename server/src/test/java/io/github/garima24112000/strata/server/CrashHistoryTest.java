package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.CrashHistory.Outcome;
import io.github.garima24112000.strata.server.CrashHistory.Unanswered;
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
        return CrashHistory.explain(State.EMPTY, answered, unanswered, through, times(through), List.of(after));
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
                2, times, List.of()));
        times.put(2L, T + 50);
        assertProblem("the log's record has the time", CrashHistory.explain(State.EMPTY, TWO, List.of(), 2, times, List.of()));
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
}
