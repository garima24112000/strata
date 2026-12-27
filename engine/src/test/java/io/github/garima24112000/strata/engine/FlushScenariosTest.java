package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.PowerLossMachine.Committed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Content;
import io.github.garima24112000.strata.engine.PowerLossMachine.Crashed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Cut;
import io.github.garima24112000.strata.engine.PowerLossMachine.Recovered;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A crash at every call to the disk while memtables are written into tables and log files are deleted (ADR-011, section 6). No file holds
 * everything, so what must be found comes from the client: its commands are run once more on a server without a disk, with the times and
 * the replies that the first server gave, and the state after each write is kept.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FlushScenariosTest {
    private static final int PROBLEMS_KEPT = 5;

    /** What was tried and what was wrong. */
    private static final class Seen {
        private int places;
        private int states;
        /** Of the states, those with a manifest that lists a table. */
        private int withTables;
        private int mostPieces;
        /** States for each row of section 6's table. One state can count for several. */
        private final Map<String, Integer> rows = new TreeMap<>(Comparator.comparingInt(ROWS::indexOf));
        private final List<String> refused = new ArrayList<>();
        private final List<String> wrong = new ArrayList<>();

        private void check(String what, Recovered found, History history, long atLeast) {
            states++;
            withTables += found.checkpoint() > 0 ? 1 : 0;
            if (found.refused() != null) {
                keep(refused, what + ": " + found.refused());
                return;
            }
            String problem = history.difference(found);
            if (problem == null && found.lastSeq() < atLeast) {
                problem = "seq " + atLeast + " must be there, and the last seq found is " + found.lastSeq();
            }
            if (problem != null) {
                keep(wrong, what + ": " + problem);
            }
        }

        /**
         * Enough refused starts are kept, so every test that uses this fails whatever else is tried. With a file that is never synced the
         * states to try grow without end, and the test would reach its time limit before it could say what is wrong.
         */
        private boolean settled() {
            return refused.size() >= PROBLEMS_KEPT;
        }

        private static void keep(List<String> problems, String problem) {
            if (problems.size() < PROBLEMS_KEPT) {
                problems.add(problem);
            }
        }

        private void count(Cut cut, int more) {
            rows(cut.lastCalls(Integer.MAX_VALUE)).forEach(row -> rows.merge(row, more, Integer::sum));
        }

        private void print(String what) {
            System.out.println("flush scenarios: " + what + ": " + places + " places, " + states + " crash states, " + withTables
                    + " with tables, at most " + mostPieces + " loose pieces; by row " + rows);
        }

        /** @param tables more states than this must have tables */
        private void assertNothingLost(int tables) {
            assertEquals(List.of(), refused);
            assertEquals(List.of(), wrong);
            assertEquals(ROWS, List.copyOf(rows.keySet()), "every row of the table");
            assertTrue(withTables > tables, "states with tables: " + withTables);
        }
    }

    /** What the client did, and the state after each write, by seq. */
    private static final class History {
        private final TreeMap<Long, List<Content>> states = new TreeMap<>(Map.of(0L, List.of()));
        private final TreeMap<Long, Long> times = new TreeMap<>(Map.of(0L, 0L));

        /** Each reply must be the one that the client got. */
        private History(List<Command> commands, List<Reply> replies) throws InterruptedException {
            StartState state = StartState.empty();
            try (Harness h = new Harness(new ImmediateCommitStage(), Harness.settings(ManualClock.frozenAt(Harness.START)), state)) {
                Client c = h.client();
                for (int i = 0; i < commands.size(); i++) {
                    Reply reply = replies.get(i);
                    h.clock.advance(reply.time() - times.lastEntry().getValue() - (times.size() == 1 ? Harness.START : 0));
                    c.send(commands.get(i));
                    assertEquals(reply.result(), c.awaitReplies(i + 1, Harness.LIMIT).getLast().result());
                    h.sync();
                    assertEquals(states.lastKey() + 1, reply.seq(), "every command of the run is a write");
                    List<Content> now = PowerLossMachine.contents(state.store());
                    for (Content before : states.lastEntry().getValue()) {
                        // Active expiry has removed it from this server's memory; another server may still have it.
                        if (!Expiry.live(before.at(), reply.time()) && now.stream().noneMatch(e -> e.key().equals(before.key()))) {
                            now.add(before);
                        }
                    }
                    states.put(reply.seq(), now);
                    times.put(reply.seq(), reply.time());
                }
            }
        }

        /** Null if the state found is the one after the last seq found. What a flush dropped may be missing, if it has expired for good. */
        private String difference(Recovered found) {
            if (!states.containsKey(found.lastSeq())) {
                return "the last seq is " + found.lastSeq() + ", and the client's last write had " + states.lastKey();
            }
            if (found.time() < times.get(found.lastSeq())) {
                return "the time starts at " + found.time() + ", the last write had " + times.get(found.lastSeq());
            }
            Map<Key, String> expected = texts(states.get(found.lastSeq()));
            Map<Key, String> actual = texts(found.contents());
            for (Content c : states.get(found.lastSeq())) {
                if (!actual.containsKey(c.key()) && !Expiry.live(c.at(), found.time())) {
                    expected.remove(c.key());
                }
            }
            if (expected.equals(actual)) {
                return null;
            }
            Map<Key, String> both = new TreeMap<>(expected);
            both.entrySet().retainAll(actual.entrySet());
            expected.entrySet().removeAll(both.entrySet());
            actual.entrySet().removeAll(both.entrySet());
            return "last seq " + found.lastSeq() + ": found " + actual + ", the client wrote " + expected;
        }
    }

    private static Map<Key, String> texts(List<Content> contents) {
        Map<Key, String> texts = new TreeMap<>();
        for (Content c : contents) {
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

    /** @param history what the client did on it */
    private record Run(PowerLossMachine machine, History history) {
    }

    private static final Map<LogLevel, Run> RUNS = new EnumMap<>(LogLevel.class);
    private static final Map<LogLevel, Seen> POWER_FAILURES = new EnumMap<>(LogLevel.class);

    /** One client, which waits for the replies to one group of commands before it sends the next. */
    private static final class Sender {
        private final Client client;
        private final List<Command> sent = new ArrayList<>();
        private List<Reply> replies = List.of();

        private Sender(Client client) {
            this.client = client;
        }

        private void send(Command... commands) throws InterruptedException {
            client.send(commands);
            sent.addAll(List.of(commands));
            replies = client.awaitReplies(sent.size(), Harness.LIMIT);
        }

        private void sendEach(Command... commands) throws InterruptedException {
            for (Command command : commands) {
                send(command);
            }
        }
    }

    /** One server that ran every kind of write over several flushes and log files, and stopped. */
    private static synchronized Run run(LogLevel level) throws Exception {
        Run done = RUNS.get(level);
        if (done != null) {
            return done;
        }
        PowerLossMachine machine = new PowerLossMachine(
                new PowerLossMachine.Settings(level, 600, 20_000, new MemtableLimits(3 * MemtableCharge.PER_KEY, Long.MAX_VALUE)), () -> 0);
        Sender c;
        try (Harness h = new Harness(machine.stage(), Harness.settings(ManualClock.frozenAt(Harness.START)), machine.state())) {
            c = new Sender(h.client());
            c.sendEach(Cmd.set("a", "1"), Cmd.rpush("l", "x", "y", "z"), Cmd.hset("h", "f", "1", "g", "2"), Cmd.setPx("e", "soon", 5));
            machine.awaitFlushes();
            c.sendEach(Cmd.lpop("l"), Cmd.hdel("h", "f"), Cmd.persist("e"), Cmd.setPx("e2", "soon", 5), Cmd.del("a"));
            h.clock.advance(10);
            c.sendEach(Cmd.lpush("l", "w"), Cmd.set("big", "b".repeat(1_300)), Cmd.incr("n"), Cmd.hset("h", "f", "3"));
            machine.awaitFlushes();
            c.send(Cmd.set("a", "2"), Cmd.rpush("m", "1", "2"), Cmd.del("l"), Cmd.rpush("l", "new"), Cmd.expire("n", 100), Cmd.incr("n"),
                    Cmd.pexpire("m", 5), Cmd.set("c", "3"), Cmd.mset("a", "4", "b", "4", "c", "4"));
            machine.awaitFlushes();
            c.send(Cmd.set("last", "in no table"));
        }
        assertEquals(List.of(), machine.warnings);
        Run run = new Run(machine, new History(c.sent, c.replies));
        RUNS.put(level, run);
        return run;
    }

    private static long committed(List<Object> notes) {
        return notes.stream().mapToLong(note -> note instanceof Committed c ? c.seq() : 0).max().orElse(0);
    }

    /** What a power failure must leave: at {@code always} everything committed, at {@code everysec} everything synced. */
    private static long safe(LogLevel level, List<Object> notes) {
        return level == LogLevel.ALWAYS ? committed(notes)
                : notes.stream().mapToLong(note -> note instanceof Committed c ? c.durable() : 0).max().orElse(0);
    }

    private static void tryStates(Seen seen, String what, Cut cut, History history, long atLeast) {
        if (seen.settled()) {
            return;
        }
        seen.places++;
        seen.mostPieces = Math.max(seen.mostPieces, cut.loosePieces());
        cut.all(left -> {
            if (!seen.settled()) {
                seen.check(what + left.what(), left.recover(), history, atLeast);
            }
        });
    }

    // ---- which row of the table in section 6 a place belongs to

    private static final List<String> ROWS = List.of("in 1", "1-2", "2-3", "3-4", "in 4", "4-5", "5-6", "6-7", "7-8", "in 8, 8-9", "after 9");
    private static final String INSTALL = "install";
    private static final Pattern CREATE = Pattern.compile("create (\\S+) \\((file \\d+)\\)");
    private static final Pattern FILE = Pattern.compile("file \\d+");

    /**
     * What had been reached at the end of these lines of the disk's record: by each table that no manifest had listed yet, and by the last
     * install with its deletions. The two threads work at the same time, so a place can belong to several rows.
     */
    private static Set<String> rows(List<String> calls) {
        Map<String, String> names = new HashMap<>();
        Map<String, String> steps = new HashMap<>(); // by the table's name, and one for the installs
        Map<String, String> whenTheSyncBegan = Map.of();
        for (String call : calls) {
            Matcher create = CREATE.matcher(call);
            if (create.matches()) {
                names.put(create.group(2), create.group(1));
            }
            Matcher file = FILE.matcher(call);
            String name = file.find() ? names.getOrDefault(file.group(), "") : "";
            if (name.startsWith("table-")) {
                steps.put(name, call.endsWith("began") ? "1-2" : call.endsWith("ended") ? "2-3" : "in 1");
            } else if (name.equals("MANIFEST.tmp")) {
                steps.values().removeIf("3-4"::equals);
                steps.put(INSTALL, call.endsWith("began") ? "4-5" : call.endsWith("ended") ? "5-6" : "in 4");
            } else if (call.startsWith("rename MANIFEST.tmp")) {
                steps.put(INSTALL, "6-7");
            } else if (call.startsWith("delete wal-")) {
                steps.put(INSTALL, "in 8, 8-9");
            } else if (call.equals("sync of the directory began")) {
                whenTheSyncBegan = Map.copyOf(steps);
            } else if (call.equals("sync of the directory ended")) {
                whenTheSyncBegan.forEach((what, step) -> steps.replace(what, step, switch (step) {
                    case "2-3" -> "3-4";
                    case "6-7" -> "7-8";
                    case "in 8, 8-9" -> "after 9";
                    default -> step;
                }));
            }
        }
        return Set.copyOf(steps.values());
    }

    /** The other thread begins a table while log files are deleted: a run in which that always happens still has all rows. */
    @Test
    void aPlaceBelongsToTheRowsOfBothThreads() {
        List<String> calls = List.of("rename MANIFEST.tmp to MANIFEST", "sync of the directory began", "sync of the directory ended",
                "delete wal-0000000000000000012.log", "create table-0000000000000000009.sst (file 21)", "sync of the directory began",
                "sync of the directory ended");
        assertEquals(Set.of("7-8"), rows(calls.subList(0, 3)));
        assertEquals(Set.of("in 8, 8-9", "in 1"), rows(calls.subList(0, 6)));
        assertEquals(Set.of("after 9", "in 1"), rows(calls));
    }

    private static synchronized Seen powerFailures(LogLevel level) throws Exception {
        Seen seen = POWER_FAILURES.get(level);
        if (seen == null) {
            Seen all = new Seen();
            Run run = run(level);
            run.machine().forEachCut(cut -> {
                int before = all.states;
                tryStates(all, level + ", power failure after call " + cut.calls() + ": ", cut, run.history(), safe(level, cut.notes()));
                all.count(cut, all.states - before);
            });
            all.print(level + ", a power failure at every call");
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

    /** Planted M3 and M6. A start that is refused has lost everything. */
    @Test
    void aPowerFailureAtEveryStepLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            powerFailures(level).assertNothingLost(100);
        }
    }

    private interface AtEachKill {
        void died(String what, Crashed crashed) throws Exception;
    }

    /** {@code kill -9} after every call, and in the middle of every write. */
    private static void forEachKill(LogLevel level, AtEachKill each) throws Exception {
        PowerLossMachine machine = run(level).machine();
        for (int calls = 0; calls <= machine.calls(); calls++) {
            for (boolean inTheNext : new boolean[] {false, true}) {
                Crashed crashed = machine.processCrashAt(calls, inTheNext);
                if (!inTheNext || crashed.calls() > calls) {
                    each.died(level + ", kill -9 after call " + calls + (inTheNext ? " and half of a write" : ""), crashed);
                }
            }
        }
    }

    /** A dead process loses nothing that it had written, so everything committed is there at both levels. */
    @Test
    void aKillAtEveryStepLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            Seen seen = new Seen();
            History history = run(level).history();
            forEachKill(level, (what, crashed) -> {
                seen.places++;
                seen.count(crashed.cut(), 1);
                try {
                    PowerLossMachine next = crashed.restart();
                    seen.check(what, next.found(), history, committed(crashed.notes()));
                    next.stage().close();
                } catch (IOException e) {
                    seen.refused.add(what + ": " + e);
                }
            });
            seen.print(level + ", kill -9 at every call");
            seen.assertNothingLost(50);
        }
    }

    /**
     * The next start trusts what the dead process had written, also what was never synced (row 6-7), and deletes files. Then the power
     * fails during that start, or right after it.
     */
    @Test
    void aKillThenAPowerFailureAtEveryStepOfTheStartLosesNothing() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            Seen seen = new Seen();
            History history = run(level).history();
            forEachKill(level, (what, crashed) -> {
                int before = crashed.calls();
                long safe = safe(level, crashed.notes());
                PowerLossMachine next = crashed.restart();
                long found = next.found().lastSeq();
                next.stage().close();
                for (int calls = before; calls <= next.callsAtStart(); calls++) {
                    Cut cut = next.cutAt(calls);
                    int states = seen.states;
                    tryStates(seen, what + ", a start, power failure after call " + calls + ": ", cut, history,
                            calls == next.callsAtStart() ? found : safe); // a start makes everything safe that it has found
                    seen.count(cut, seen.states - states);
                }
            });
            seen.print(level + ", kill -9 at every call, then a power failure at every call of the start");
            seen.assertNothingLost(1_000);
        }
    }

    /**
     * Planted M10, row 6-7. The new manifest has its name, and it is not safe. The next start reads it, and deletes the log files that it
     * makes superfluous. If the sync behind the rename has failed, no later sync makes that name safe: only a new manifest does.
     */
    @Test
    void aKillAfterTheRenameThenAPowerFailure() throws Exception {
        for (boolean syncFailed : new boolean[] {false, true}) {
            LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE));
            PowerLossDisk left;
            try (Harness h = FlushKit.start(log, Harness.START)) {
                FlushKit.run(h, Cmd.set("a", "1".repeat(600)));
                MemtableKit.freeze(h);
                FlushKit.awaitInstalled(log);
                FlushKit.run(h, Cmd.set("a", "2".repeat(600)), Cmd.set("b", "3".repeat(600)), Cmd.set("c", "4".repeat(600)));
                log.gate.hold(Kind.RENAME, "MANIFEST");
                MemtableKit.freeze(h);
                log.gate.awaitHeld();
                if (syncFailed) {
                    log.disk.failDirectorySyncs(1);
                    log.gate.release();
                    log.flusher().await(Flusher::isStopped);
                    left = log.disk.afterProcessCrash();
                } else {
                    log.gate.hold(Kind.SYNC_DIRECTORY);
                    log.gate.release(Kind.RENAME);
                    while (FlushKit.checkpoint(log) != 4) {
                        Thread.sleep(1);
                    }
                    left = log.gate.between(log.disk::afterProcessCrash);
                    log.gate.release();
                }
            }
            Map<String, String> all = FlushKit.content(log);
            assertEquals(3, all.size());
            int before = left.calls();
            int logFiles = logFiles(left.list());
            LogOnTestDisk next = restartOn(left);
            assertEquals(4, next.log.checkpoint(), "the start trusts the new manifest");
            assertTrue(logFiles(next.disk.list()) < logFiles, "and deletes log files");
            int[] states = {0};
            for (int calls = before; calls <= left.calls(); calls++) {
                String what = (syncFailed ? "after a failed sync" : "after a kill") + ", power failure after call " + calls + ": ";
                left.cutAt(calls).all(state -> {
                    states[0]++;
                    try {
                        assertEquals(all, FlushKit.content(restartOn(state.disk())), () -> what + state.what());
                    } catch (IOException e) {
                        throw new AssertionError(what + state.what() + ": " + e.getMessage(), e);
                    }
                });
            }
            System.out.println("flush scenarios: the manifest's name is not safe, "
                    + (syncFailed ? "its sync failed" : "kill -9 before its sync") + ": " + states[0] + " crash states");
        }
    }

    private static int logFiles(List<String> names) {
        return (int) names.stream().filter(name -> name.startsWith("wal-")).count();
    }

    private static LogOnTestDisk restartOn(PowerLossDisk disk) throws IOException {
        return new LogOnTestDisk(disk, LogOnTestDisk.SMALL, LogLimits.of(LogLevel.ALWAYS, LogOnTestDisk.NO_LIMIT),
                new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE), UnaryOperator.identity());
    }
}
