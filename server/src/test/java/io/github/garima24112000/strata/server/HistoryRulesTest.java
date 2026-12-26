package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Expiry;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.History.How;
import io.github.garima24112000.strata.server.HistoryChecker.Broken;
import io.github.garima24112000.strata.server.HistoryChecker.Crash;
import io.github.garima24112000.strata.server.HistoryChecker.Found;
import io.github.garima24112000.strata.server.HistoryChecker.KeyState;
import io.github.garima24112000.strata.server.HistoryChecker.Need;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import io.github.garima24112000.strata.server.HistoryChecker.Problem;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import io.github.garima24112000.strata.server.HistoryChecker.Tables;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * For each rule of ADR-005, section 4, a right history and wrong ones that the checker must reject. They are written as in a history
 * file, with two spaces or more where the file has a tab, and without the clients' clocks.
 */
@Tag("layer-independent") // starts no server
class HistoryRulesTest {

    private static History history(String text) throws IOException {
        StringBuilder file = new StringBuilder(HistoryFile.FIRST_LINE).append('\n');
        for (String line : text.strip().split("\n")) {
            String[] fields = line.strip().split(" {2,}");
            if (fields.length == 9) { // a command: the clocks go behind its time
                fields[6] += "\t0\t0";
            }
            file.append(String.join("\t", fields)).append('\n');
        }
        return HistoryFile.parse(file.toString());
    }

    private static void right(String text) throws IOException {
        assertEquals(List.of(), HistoryChecker.check(history(text)));
    }

    private static void wrong(String expected, String text) throws IOException {
        List<String> problems = HistoryChecker.check(history(text));
        assertTrue(problems.stream().anyMatch(p -> p.contains(expected)), expected + " in " + problems);
    }

    /** {@code text} is right, and wrong once {@code line} is replaced. */
    private static void onlyRightWith(String text, String line, String instead, String expected) throws IOException {
        assertTrue(text.contains(line), line);
        right(text);
        wrong(expected, text.replace(line, instead));
    }

    // ---- R1

    private static final String TWO_STARTS = """
            start 1  always  B 100  from-seq 0
            1  1  0  OK  1  1  1000  SET a 1  +OK
            1  2  0  OK  2  2  1001  SET b 1  +OK
            1  2  1  OK  -  2  1002  GET a    $1
            end 1  power  committed 2  failed-from -  lost-bytes 0
            start 2  always  B 100  from-seq 2
            2  1  0  OK  -  2  1003  MGET a b  *2 1 1
            2  1  1  OK  3  3  1004  DEL a     :1
            end 2  stop  committed 3  failed-from -  lost-bytes 0
            """;

    @Test
    void r1OneOrder() throws IOException {
        onlyRightWith(TWO_STARTS, "OK  3  3  1004", "OK  4  4  1004", "seqs are not exactly 3..4");
        onlyRightWith(TWO_STARTS, "OK  2  2  1001", "OK  1  1  1001", "seq 1 assigned twice");
        onlyRightWith(TWO_STARTS, "OK  -  2  1002  GET a    $1", "OK  -  1  1002  GET a    $1", "position went back");
        onlyRightWith(TWO_STARTS, "-  2  1002", "-  2  1000", "time went back");
        // Over a restart: the server knows the time of its last record, 1001.
        right(TWO_STARTS.replace("-  2  1003", "-  2  1001"));
        onlyRightWith(TWO_STARTS, "-  2  1003", "-  2  1000", "the time of a command that executed earlier");
    }

    // ---- R2

    @Test
    void r2EveryReplyIsRight() throws IOException {
        onlyRightWith(TWO_STARTS, "GET a    $1", "GET a    $2", "received Bulk[2]");
        onlyRightWith(TWO_STARTS, "OK  -  2  1002  GET a    $1", "OK  -  2  1002  DEL a    :0", "received Int[value=0]");
        onlyRightWith(TWO_STARTS, "*2 1 1", "*2 1 ~", "MGET");
        onlyRightWith(TWO_STARTS, "1  1  0  OK  1", "1  1  0  UNCERTAIN  1", "does not mean UNCERTAIN");
    }

    @Test
    void aRejectedWriteIsNeverThere() throws IOException {
        String text = """
                start 1  always  B 100  from-seq 0
                1  1  0  OK        1  1  1000  SET a 1     +OK
                1  1  1  REJECTED  -  1  1000  SET a 2 NX  $~
                1  1  2  REJECTED  -  1  1000  LPUSH a 1   -WRONGTYPE Operation against a key holding the wrong kind of value
                end 1  kill  committed 1  failed-from -  lost-bytes 0
                start 2  always  B 100  from-seq 1
                2  1  0  OK        -  1  1000  GET a       $1
                end 2  stop  committed 1  failed-from -  lost-bytes 0
                """;
        onlyRightWith(text, "GET a       $1", "GET a       $2", "received Bulk[2]");
        onlyRightWith(text, "REJECTED  -  1  1000  SET a 2", "REJECTED  2  2  1000  SET a 2", "it was rejected, and has a seq");
    }

    // ---- R3

    private static final String FIVE_WRITES = """
            start 1  always  B 100  from-seq 0
            1  1  0  OK         1  1  1000  SET a 1       +OK
            1  1  1  OK         2  2  1000  SET a 2       +OK
            1  1  2  OK         3  3  1000  SET b 1       +OK
            1  1  3  OK         4  4  1000  DEL b         :1
            1  1  4  UNCERTAIN  5  5  1000  MSET x 5 y 5  ~
            end 1  power  committed 4  failed-from -  lost-bytes 0
            """;

    private static HistoryChecker after(String text) throws IOException {
        HistoryChecker checker = new HistoryChecker(State.EMPTY);
        for (History.Start start : history(text).starts()) {
            checker.run(start);
        }
        assertEquals(List.of(), checker.problems());
        return checker;
    }

    private static State state(long seq, String... keysAndValues) {
        Map<Key, KeyState> entries = new HashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            entries.put(Key.of(ascii(keysAndValues[i])), new KeyState(ascii(keysAndValues[i + 1]), Expiry.NONE));
        }
        return new State(seq, entries);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static List<Problem> powerFailure(String text, State found) throws IOException {
        HistoryChecker checker = after(text);
        Need need = checker.need(history(text).starts().getLast());
        return checker.afterCrash(new Crash(How.POWER, Persistence.Durability.ALWAYS, 100, need, 4, false, (from, to) -> to - from),
                new Found(null, found));
    }

    /** The rule that sounds right: every key with an acknowledged {@code SET} exists. */
    private static boolean everyAcknowledgedKeyExists(String text, State found) throws IOException {
        return history(text).starts().getFirst().entries().stream().map(History.Entry::op)
                .filter(op -> op.received() != null && op.command() instanceof Command.Set)
                .allMatch(op -> found.entries().containsKey(((Command.Set) op.command()).key()));
    }

    /**
     * The history of ADR-005, section 4, "Why 'every acknowledged key exists' is wrong": that rule accepts a state with an old value, a
     * deleted key and half an {@code MSET}, and it complains about the right one.
     */
    @Test
    void r3EveryAcknowledgedKeyExistsIsNotEnough() throws IOException {
        for (long seq = 0; seq <= 5; seq++) { // whichever seq the server says it has
            State found = state(seq, "a", "1", "b", "1", "x", "5");
            assertTrue(everyAcknowledgedKeyExists(FIVE_WRITES, found));
            List<Problem> problems = powerFailure(FIVE_WRITES, found);
            assertTrue(problems.stream().anyMatch(p -> p.broken() == Broken.PREFIX), "seq " + seq + ": " + problems);
        }
        State right = state(4, "a", "2");
        assertEquals(List.of(), powerFailure(FIVE_WRITES, right));
        assertFalse(everyAcknowledgedKeyExists(FIVE_WRITES, right));
        assertEquals(List.of(), powerFailure(FIVE_WRITES, state(5, "a", "2", "x", "5", "y", "5")));
    }

    @Test
    void r3TheRecoveredStateIsAPrefix() throws IOException {
        Map<String, State> wrong = Map.of(
                "a is =1 and must be =2", state(4, "a", "1"),
                "b is =1 and must be absent", state(4, "a", "2", "b", "1"),
                "y is absent and must be =5", state(5, "a", "2", "x", "5"),
                "a is absent and must be =2", state(4),
                "the last seq found is 6", state(6, "a", "2", "x", "5", "y", "5"));
        for (Map.Entry<String, State> one : wrong.entrySet()) {
            List<Problem> problems = powerFailure(FIVE_WRITES, one.getValue());
            assertEquals(1, problems.size(), problems.toString());
            assertEquals(Broken.PREFIX, problems.getFirst().broken());
            assertTrue(problems.getFirst().text().contains(one.getKey()), problems.toString());
        }
        State expiring = new State(4, Map.of(Key.of(ascii("a")), new KeyState(ascii("2"), 5_000)));
        assertTrue(powerFailure(FIVE_WRITES, expiring).getFirst().text().contains("a is @5000=2 and must be =2"));
    }

    /** The same through the next start's replies. */
    @Test
    void r3ThroughTheNextStart() throws IOException {
        String next = FIVE_WRITES + """
                start 2  always  B 100  from-seq 4
                2  1  0  OK  -  4  1000  MGET a b x y  *4 2 ~ ~ ~
                end 2  stop  committed 4  failed-from -  lost-bytes 0
                """;
        for (String wrong : List.of("*4 1 ~ ~ ~", "*4 2 1 ~ ~", "*4 2 ~ 5 ~", "*4 2 ~ 5 5")) {
            onlyRightWith(next, "*4 2 ~ ~ ~", wrong, "MGET");
        }
        right(next.replace("from-seq 4", "from-seq 5").replace("-  4  1000", "-  5  1000").replace("*4 2 ~ ~ ~", "*4 2 ~ 5 5"));
    }

    // ---- R4

    private static String oneWrite(String level, String how, String client2, String end, long found) {
        return """
                start 1  LEVEL  B 100  from-seq 0
                1  1  0  UNCERTAIN  1  1  1000  SET a 1  ~
                CLIENT2
                end 1  HOW  committed 2  END
                start 2  LEVEL  B 100  from-seq FOUND
                end 2  stop  committed 0  failed-from -  lost-bytes 0
                """.replace("LEVEL", level).replace("HOW", how).replace("CLIENT2\n", client2).replace("END", end)
                .replace("FOUND", Long.toString(found));
    }

    @Test
    void r4NothingAcknowledgedOrSeenIsLost() throws IOException {
        String none = "failed-from -  lost-bytes 50";
        String read = "1  2  0  OK  -  1  1001  GET a  $1\n";
        String write = "1  2  0  OK  2  2  1001  SET b 1  +OK\n";
        for (String how : List.of("kill", "power")) {
            right(oneWrite("always", how, "", none, 0)); // nobody was told
            right(oneWrite("always", how, read, none, 1));
            wrong("a write that a client saw is lost: seq 1", oneWrite("always", how, read, none, 0));
            right(oneWrite("always", how, write, none, 2));
            wrong("acknowledged write lost: seq 2", oneWrite("always", how, write, none, 1));
        }
        // A reply that something is not there is a promise too.
        String gone = "1  2  0  OK  2  2  1001  DEL a  :1\n1  3  0  OK  -  2  1001  EXISTS a  :0\n";
        wrong("lost: seq 2", oneWrite("always", "power", gone.replace("1  2  0  OK  2  2  1001  DEL a  :1", "1  2  0  UNCERTAIN  2  2  1001  DEL a  ~"), none, 1));
        // A key that was never written, and a reply that promises nothing.
        right(oneWrite("always", "power", "1  2  0  OK  -  1  1001  GET other  $~\n1  2  1  OK  -  1  1001  PING  +PONG\n", none, 0));
        wrong("lost: seq 1", oneWrite("always", "power", "1  2  0  OK  -  1  1001  DBSIZE  :1\n", none, 0));
    }

    @Test
    void r4EverysecLosesAtMostB() throws IOException {
        String write = "1  2  0  OK  2  2  1001  SET b 1  +OK\n";
        right(oneWrite("everysec", "power", write, "failed-from -  lost-bytes 100", 0));
        wrong("101 bytes in the log, and at most 100 may be", oneWrite("everysec", "power", write, "failed-from -  lost-bytes 101", 0));
        // A process crash loses nothing, unless a sync had failed before it.
        wrong("acknowledged write lost: seq 2", oneWrite("everysec", "kill", write, "failed-from -  lost-bytes 10", 1));
        right(oneWrite("everysec", "kill", write, "failed-from 3 sync  lost-bytes 10", 1));
        wrong("acknowledged write lost: seq 2", oneWrite("everysec", "kill", write, "failed-from 3 write  lost-bytes 10", 1));
        wrong("101 bytes", oneWrite("everysec", "kill", write, "failed-from 3 sync  lost-bytes 101", 1));
    }

    // ---- R5

    @Test
    void r5AStartNeverRefuses() throws IOException {
        HistoryChecker checker = after(FIVE_WRITES);
        Crash crash = new Crash(How.POWER, Persistence.Durability.ALWAYS, 100, Need.NOTHING, 4, false, (from, to) -> 0);
        List<Problem> problems = checker.afterCrash(crash, new Found("the log is damaged", null));
        assertEquals(Broken.START, problems.getFirst().broken());
        assertTrue(problems.getFirst().text().contains("the log is damaged"), problems.toString());
    }

    // ---- R6

    private static final String FAILURE = """
            start 1  always  B 100  from-seq 0
            1  1  0  OK         1  1  1000  SET a 1  +OK
            1  1  1  UNCERTAIN  2  2  1000  SET a 2  -UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown
            1  2  0  OK         -  2  1001  GET a    $1
            1  2  1  REJECTED   -  2  1001  SET a 3  -READONLY persistence failed at seq 2; no writes are accepted until restart
            end 1  kill  committed 1  failed-from 2 sync  lost-bytes 0
            start 2  always  B 100  from-seq 2
            2  1  0  OK         -  2  1002  GET a    $2
            end 2  stop  committed 2  failed-from -  lost-bytes 0
            """;

    /** The write of seq 2 comes back at the restart, behind the read that did not see it. */
    @Test
    void r6AfterAFailure() throws IOException {
        onlyRightWith(FAILURE, "1  2  0  OK         -  2  1001  GET a    $1", "1  2  0  OK         -  2  1001  GET a    $2", "received Bulk[2]");
        onlyRightWith(FAILURE, "1  2  0  OK         -  2  1001  GET a    $1", "1  2  0  OK         -  2  1001  GET a    $~", "received Nil");
        onlyRightWith(FAILURE, "2  1  0  OK         -  2  1002  GET a    $2", "2  1  0  OK         -  2  1002  GET a    $1", "received Bulk[1]");
        // It may be missing as well: nobody was told that it is there.
        right(FAILURE.replace("from-seq 2", "from-seq 1").replace("2  1  0  OK         -  2  1002  GET a    $2", "2  1  0  OK  -  1  1002  GET a  $1"));
        wrong("acknowledged write lost: seq 1",
                FAILURE.replace("from-seq 2", "from-seq 0").replace("2  1  0  OK         -  2  1002  GET a    $2", "2  1  0  OK  -  0  1002  GET a  $~"));
    }

    // ---- R7

    /** Seq 2 is lost, and used again by another write. */
    private static final String SEQ_USED_AGAIN = """
            start 1  always  B 100  from-seq 0
            1  1  0  OK         1  1  1000  RPUSH l x y  :2
            1  2  0  UNCERTAIN  2  2  1000  LPOP l       ~
            1  2  1  UNCERTAIN  3  3  1000  SET a 3      ~
            end 1  power  committed 1  failed-from -  lost-bytes 0
            start 2  always  B 100  from-seq 1
            2  1  0  OK         2  2  1001  SET b 2      +OK
            2  1  1  OK         3  3  1001  LPOP l       $x
            2  1  2  OK         -  3  1001  MGET a b     *2 ~ 2
            end 2  power  committed 3  failed-from -  lost-bytes 0
            start 3  always  B 100  from-seq 3
            3  1  0  OK         4  4  1002  LPOP l       $y
            end 3  stop  committed 4  failed-from -  lost-bytes 0
            """;

    @Test
    void r7TheNextStart() throws IOException {
        onlyRightWith(SEQ_USED_AGAIN, "*2 ~ 2", "*2 3 2", "MGET"); // seq 3 of the first start is back
        onlyRightWith(SEQ_USED_AGAIN, "2  2  1001  SET b 2", "4  4  1001  SET b 2", "seqs are not exactly 2..4"); // not from P + 1 on
        onlyRightWith(SEQ_USED_AGAIN, "LPOP l       $y", "LPOP l       $x", "popped more often than it was pushed"); // over two starts
        onlyRightWith(SEQ_USED_AGAIN, "start 1  always  B 100  from-seq 0", "start 1  always  B 100  from-seq 1", "something before it is missing");
    }

    // ---- R8

    private static List<Problem> tables(State inTables, long committed, long found) throws IOException {
        return after(FIVE_WRITES).afterCrash(new Tables(null, inTables, 0), committed, found);
    }

    @Test
    void r8TheTablesAloneAreTheWritesUpToK() throws IOException {
        assertEquals(List.of(), tables(State.EMPTY, 4, 4)); // no tables
        assertEquals(List.of(), tables(state(4, "a", "2"), 4, 4));
        assertEquals(List.of(), tables(state(4, "a", "2"), 5, Long.MAX_VALUE)); // the start refused: R5 is about that
        Map<String, List<Problem>> wrong = Map.of(
                "a is =1 and must be =2", tables(state(4, "a", "1"), 4, 4), // an older version
                "a is absent and must be =2", tables(state(4), 4, 4), // a write is missing
                "b is =1 and must be absent", tables(state(4, "a", "2", "b", "1"), 4, 4), // a deletion is missing
                "x is =5 and must be absent", tables(state(4, "a", "2", "x", "5"), 4, 4), // a write after K
                "only those up to 4 were committed", tables(state(5, "a", "2", "x", "5", "y", "5"), 4, 5),
                "the start finds only those up to 3", tables(state(4, "a", "2"), 4, 3), // K is above D
                "cannot be read: gone", after(FIVE_WRITES).afterCrash(new Tables("gone", State.EMPTY, 0), 4, 4));
        wrong.forEach((text, problems) -> {
            assertEquals(1, problems.size(), text + ": " + problems);
            assertEquals(Broken.TABLES, problems.getFirst().broken());
            assertTrue(problems.getFirst().text().contains(text), problems.toString());
        });
    }

    /** What had expired by the manifest's clock floor may be missing, and nothing else. */
    @Test
    void r8AnExpiredEntryMayBeMissing() throws IOException {
        HistoryChecker checker = after("start 1  always  B 100  from-seq 0\n1  1  0  OK  1  1  1000  SET a 1 PX 50  +OK\n"
                + "end 1  power  committed 1  failed-from -  lost-bytes 0\n");
        assertEquals(List.of(), checker.afterCrash(new Tables(null, state(1), 1_051), 1, 1));
        assertEquals(1, checker.afterCrash(new Tables(null, state(1), 1_050), 1, 1).size());
    }

    @Test
    void r8TheNextStartIsNotBelowK() throws IOException {
        String text = oneWrite("everysec", "power", "1  2  0  OK  2  2  1001  SET b 1  +OK\n", "failed-from -  lost-bytes 0  tables-through 1", 1);
        right(text);
        wrong("the tables held the writes up to seq 1, but the next start goes on from 0", text.replace("from-seq 1\n", "from-seq 0\n"));
    }

    // ---- commands with an unknown place

    @Test
    void aWriteOfWhichNobodyKnowsAnythingIsNotThere() throws IOException {
        String text = """
                start 1  always  B 100  from-seq 0
                1  1  0  OK         1  1  1000  SET a 1  +OK
                1  1  1  UNCERTAIN  ?  ?  ?     SET a 2  ~
                end 1  kill  committed 1  failed-from -  lost-bytes 0
                start 2  always  B 100  from-seq 1
                2  1  0  OK         -  1  1000  GET a    $1
                end 2  stop  committed 1  failed-from -  lost-bytes 0
                """;
        onlyRightWith(text, "from-seq 1\n", "from-seq 2\n", "the last seq found is 2, but the last write had seq 1");
        onlyRightWith(text, "UNCERTAIN  ?  ?  ?     SET a 2  ~", "OK  ?  ?  ?     SET a 2  +OK", "so its place is known");
    }

    @Test
    void whatACommandReliedOn() throws IOException {
        HistoryChecker checker = after(FIVE_WRITES);
        Need need = checker.needWith(Need.NOTHING, new Op(9, 0, History.decode(List.of(ascii("GET"), ascii("b"))),
                Result.NIL, 0, 3, 1000));
        assertEquals(3, need.seq()); // at its position, not at the end
    }
}
