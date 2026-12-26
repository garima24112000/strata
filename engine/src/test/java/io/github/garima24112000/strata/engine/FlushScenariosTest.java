package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.PowerLossMachine.Committed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Content;
import io.github.garima24112000.strata.engine.PowerLossMachine.Crashed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Cut;
import io.github.garima24112000.strata.engine.PowerLossMachine.LeftOver;
import io.github.garima24112000.strata.engine.PowerLossMachine.Recovered;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A crash at every call to the disk while memtables are written into tables (ADR-011, section 6). No log file is deleted yet, so the log
 * alone, read from seq 1, says what must be found: what a start makes of manifest, tables and log is compared with that, each time.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FlushScenariosTest {
    /** All states are tried at a power failure with at most this many loose pieces, otherwise the usual ones. */
    private static final int ALL_STATES = 8;
    private static final int PROBLEMS_KEPT = 5;

    /** What was tried and what was wrong. */
    private static final class Seen {
        private int places;
        private int states;
        /** Of the states, those with a manifest that lists a table. */
        private int withTables;
        private final List<String> refused = new ArrayList<>();
        private final List<String> wrong = new ArrayList<>();

        private void check(String what, Recovered found, Recovered log, long atLeast) {
            states++;
            withTables += found.checkpoint() > 0 ? 1 : 0;
            if (found.refused() != null) {
                keep(refused, what + ": " + found.refused());
                return;
            }
            String problem = difference(found, log);
            if (problem == null && found.lastSeq() < atLeast) {
                problem = "seq " + atLeast + " had been committed, and the last seq found is " + found.lastSeq();
            }
            if (problem != null) {
                keep(wrong, what + ": " + problem);
            }
        }

        private static void keep(List<String> problems, String problem) {
            if (problems.size() < PROBLEMS_KEPT) {
                problems.add(problem);
            }
        }

        private void print(String what) {
            System.out.println("flush scenarios: " + what + ": " + places + " places, " + states + " crash states, " + withTables + " with tables");
        }
    }

    /** Null if both say the same. What a flush dropped may be missing, if it has expired for good. */
    private static String difference(Recovered found, Recovered log) {
        if (log.refused() != null) {
            return "the log alone does not start: " + log.refused();
        }
        if (found.lastSeq() != log.lastSeq()) {
            return "the last seq is " + found.lastSeq() + ", the log's is " + log.lastSeq();
        }
        if (found.time() < log.time()) {
            return "the time starts at " + found.time() + ", the log's last record has " + log.time();
        }
        Map<Key, String> expected = texts(log);
        Map<Key, String> actual = texts(found);
        for (Content c : log.contents()) {
            if (!actual.containsKey(c.key()) && !Expiry.live(c.at(), found.time())) {
                expected.remove(c.key());
            }
        }
        return expected.equals(actual) ? null : "found " + actual + ", the log says " + expected;
    }

    private static Map<Key, String> texts(Recovered recovered) {
        Map<Key, String> texts = new TreeMap<>();
        for (Content c : recovered.contents()) {
            StringBuilder text = new StringBuilder("at " + c.at() + ":");
            if (c.string() != null) {
                text.append(' ').append(Cmd.text(c.string()));
            } else if (c.list() != null) {
                c.list().forEach(e -> text.append(" [").append(Cmd.text(e)).append(']'));
            } else {
                c.hash().forEach((field, value) -> text.append(' ').append(field).append('=').append(Cmd.text(value)));
            }
            texts.put(c.key(), text.toString());
        }
        return texts;
    }

    private static final Map<LogLevel, PowerLossMachine> RUNS = new EnumMap<>(LogLevel.class);
    private static final Map<LogLevel, Seen> POWER_FAILURES = new EnumMap<>(LogLevel.class);

    /** One server that ran every kind of write over several flushes and log files, and stopped. */
    private static synchronized PowerLossMachine run(LogLevel level) throws Exception {
        PowerLossMachine done = RUNS.get(level);
        if (done != null) {
            return done;
        }
        PowerLossMachine machine = new PowerLossMachine(
                new PowerLossMachine.Settings(level, 600, 20_000, new MemtableLimits(3 * MemtableCharge.PER_KEY, Long.MAX_VALUE)), () -> 0);
        try (Harness h = new Harness(machine.stage(), Harness.settings(ManualClock.frozenAt(Harness.START)), machine.state())) {
            FlushKit.run(h, Cmd.set("a", "1"), Cmd.rpush("l", "x", "y", "z"), Cmd.hset("h", "f", "1", "g", "2"), Cmd.setPx("e", "soon", 5));
            machine.awaitFlushes();
            FlushKit.run(h, Cmd.lpop("l"), Cmd.hdel("h", "f"), Cmd.persist("e"), Cmd.setPx("e2", "soon", 5), Cmd.del("a"));
            h.clock.advance(10);
            FlushKit.run(h, Cmd.lpush("l", "w"), Cmd.set("big", "b".repeat(1_300)), Cmd.incr("n"), Cmd.hset("h", "f", "3"));
            machine.awaitFlushes();
            Client c = h.client();
            c.send(Cmd.set("a", "2"), Cmd.rpush("m", "1", "2"), Cmd.del("l"), Cmd.rpush("l", "new"), Cmd.expire("n", 100), Cmd.incr("n"),
                    Cmd.pexpire("m", 5), Cmd.set("c", "3"), Cmd.mset("a", "4", "b", "4", "c", "4"));
            c.awaitReplies(9, Harness.LIMIT);
            machine.awaitFlushes();
            FlushKit.run(h, Cmd.set("last", "in no table"));
        }
        assertEquals(List.of(), machine.warnings);
        RUNS.put(level, machine);
        return machine;
    }

    private static long committed(List<Object> notes) {
        return notes.stream().mapToLong(note -> note instanceof Committed c ? c.seq() : 0).max().orElse(0);
    }

    private static void tryStates(Seen seen, String what, Cut cut, long atLeast, Random random) {
        seen.places++;
        java.util.function.Consumer<LeftOver> check = left ->
                seen.check(what + left.what(), left.recover(), left.recoverFromTheLogAlone(), atLeast);
        if (cut.loosePieces() <= ALL_STATES) {
            cut.all(check);
        } else {
            cut.usual(random).forEach(check);
        }
    }

    /** At {@code always} everything committed must be there; at {@code everysec} a power failure may take the end of the log. */
    private static synchronized Seen powerFailures(LogLevel level) throws Exception {
        Seen seen = POWER_FAILURES.get(level);
        if (seen == null) {
            Seen all = new Seen();
            long seed = new Random().nextLong();
            Random random = new Random(seed);
            run(level).forEachCut(cut -> tryStates(all, level + ", seed " + seed + ", power failure after call " + cut.calls() + ": ", cut,
                    level == LogLevel.ALWAYS ? committed(cut.notes()) : 0, random));
            all.print(level + ", a power failure at every call");
            assertTrue(!all.refused.isEmpty() || !all.wrong.isEmpty() || all.withTables > 100, "states with tables: " + all.withTables);
            POWER_FAILURES.put(level, all);
            seen = all;
        }
        return seen;
    }

    /** Planted M5 and M7. */
    @Test
    void aPowerFailureAtEveryStepStarts() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            assertEquals(List.of(), powerFailures(level).refused);
        }
    }

    @Test
    void aPowerFailureAtEveryStepLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            assertEquals(List.of(), powerFailures(level).wrong);
        }
    }

    private interface AtEachKill {
        void died(String what, Crashed crashed, long committed) throws Exception;
    }

    /** {@code kill -9} after every call, and in the middle of every write. */
    private static void forEachKill(LogLevel level, AtEachKill each) throws Exception {
        PowerLossMachine machine = run(level);
        for (int calls = 0; calls <= machine.calls(); calls++) {
            for (boolean inTheNext : new boolean[] {false, true}) {
                Crashed crashed = machine.processCrashAt(calls, inTheNext);
                if (!inTheNext || crashed.calls() > calls) {
                    each.died(level + ", kill -9 after call " + calls + (inTheNext ? " and half of a write" : ""), crashed,
                            committed(crashed.notes()));
                }
            }
        }
    }

    /** A dead process loses nothing that it had written, so everything committed is there at both levels. */
    @Test
    void aKillAtEveryStepLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            Seen seen = new Seen();
            forEachKill(level, (what, crashed, committed) -> {
                Recovered log = crashed.recoverFromTheLogAlone();
                seen.places++;
                try {
                    PowerLossMachine next = crashed.restart();
                    seen.check(what, next.found(), log, committed);
                    next.stage().close();
                } catch (IOException e) {
                    seen.refused.add(what + ": " + e);
                }
            });
            seen.print(level + ", kill -9 at every call");
            assertEquals(List.of(), seen.refused);
            assertEquals(List.of(), seen.wrong);
            assertTrue(seen.withTables > 50, "states with tables: " + seen.withTables);
        }
    }

    /**
     * The next start trusts what the dead process had written, also what was never synced (ADR-011, section 6, row 6-7). Then the power
     * fails during that start, or right after it.
     */
    @Test
    void aKillThenAPowerFailureAtEveryStepOfTheStartLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            Seen seen = new Seen();
            long seed = new Random().nextLong();
            Random random = new Random(seed);
            forEachKill(level, (what, crashed, committed) -> {
                int before = crashed.calls();
                PowerLossMachine next = crashed.restart();
                next.stage().close();
                for (int calls = before; calls <= next.callsAtStart(); calls++) {
                    tryStates(seen, what + ", a start, seed " + seed + ", power failure after call " + calls + ": ", next.cutAt(calls),
                            level == LogLevel.ALWAYS ? committed : 0, random);
                }
            });
            seen.print(level + ", kill -9 at every call, then a power failure at every call of the start");
            assertEquals(List.of(), seen.refused);
            assertEquals(List.of(), seen.wrong);
            assertTrue(seen.withTables > 1_000, "states with tables: " + seen.withTables);
        }
    }
}
