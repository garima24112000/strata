package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Effect;
import io.github.garima24112000.strata.engine.LogRecords;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.History.Start;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import io.github.garima24112000.strata.server.HistoryChecker.Part;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What happened up to a crash, as far as it can be known, against what the restarted server shows (ADR-004, section 10).
 *
 * <p>For every reply that was released, its seq is known. For the last few commands before the kill it is not: they may have
 * been written without a reply. So the seqs nobody was told about are given to those commands in every way that keeps each
 * client's order, and at least one way must explain all replies and everything read after the restart. The commands are applied, not
 * what the log says about them, so a mistake in the log's encoding cannot hide itself.
 *
 * <p>Several ways may fit what was read. So each record of the log must also be exactly the one that the command given its seq makes
 * ({@link ExpectedRecord}). A record only chooses among commands that clients sent, in an order they can have had; one that no such
 * command makes is a failure, and so is one that differs from its acknowledged command.
 */
final class CrashHistory {
    /** Far above what a run needs; reaching it fails the run instead of filling the heap. */
    private static final int MOST_STATES = 200_000;

    /** A command sent without its reply being released: whether it ran is not known. */
    record Unanswered(int client, int index, Command command) {
    }

    /**
     * @param problems why no way fits; empty if one does
     * @param ops the whole part's commands with their seqs, in the way that fits
     * @param end the state after them
     * @param found how many writes were in the log without a reply
     */
    record Outcome(List<String> problems, List<Op> ops, State end, int found) {
    }

    /** {@code start} with the seqs that {@link #explain} found for its commands without a reply. */
    static Start resolved(Start start, Outcome outcome, Map<Long, Long> times) {
        Map<List<Integer>, Op> found = new HashMap<>();
        outcome.ops().forEach(op -> found.put(List.of(op.client(), op.index()), op));
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : start.entries()) {
            Op op = entry.seq() == Entry.UNKNOWN ? found.get(List.of(entry.client(), entry.index())) : null;
            entries.add(op == null ? entry : new Entry(entry.client(), entry.index(), entry.args(), entry.outcome(), op.seq(), op.seq(),
                    times.get(op.seq()), entry.sent(), entry.received(), entry.reply()));
        }
        return new Start(start.level(), start.limit(), start.fromSeq(), entries, start.end());
    }

    /**
     * What {@link #explain} has to judge if the machine lost its power, and perhaps the log failed before (LazyFS, ADR-005, section 7).
     * <ul>
     *   <li>Whoever got {@code -UNCERTAIN} knows as much as one who got no reply. What came after the failure at F was refused, or saw the
     *       state at F - 1; it is left out, because writes from F on may be there after the restart (R6).
     *   <li>Under {@code everysec} acknowledged writes behind {@code through} may be missing, with everything their clients did later. The
     *       caller checks how much is lost. Under {@code always} they stay in, and {@link #explain} complains.
     * </ul>
     */
    static List<Entry> afterPowerFailure(Start start, long through) {
        long failure = History.failedFrom(start.entries());
        Set<Integer> lost = new HashSet<>();
        List<Entry> left = new ArrayList<>();
        for (Entry e : start.entries()) { // each client's in order
            boolean refused = e.reply() instanceof Result.Err error && error.text().startsWith("READONLY");
            if (e.outcome() == History.Outcome.UNCERTAIN && e.seq() != 0) {
                if (!lost.contains(e.client())) {
                    left.add(new Entry(e.client(), e.index(), e.args(), e.outcome(), Entry.UNKNOWN, Entry.UNKNOWN, Entry.UNKNOWN, e.sent(),
                            Entry.UNKNOWN, null));
                }
            } else if (refused || e.outcome() == History.Outcome.UNCERTAIN || failure != 0 && e.seq() == 0 && e.position() >= failure) {
                continue;
            } else if (start.level() == Persistence.Durability.EVERYSEC && e.position() > through) {
                lost.add(e.client());
            } else {
                left.add(e);
            }
        }
        return left;
    }

    /**
     * Explains one start that ended with a kill.
     *
     * @param state the state it had started in
     * @param log every record from seq 1 on
     */
    static Outcome explain(State state, Start start, long through, LogRecords log, List<Op> after) {
        return explain(state, start, through, log.times(), log.effects(), after);
    }

    static Outcome explain(State state, Start start, long through, Map<Long, Long> times, TreeMap<Long, List<Effect>> effects, List<Op> after) {
        List<Op> answered = new ArrayList<>();
        Map<Integer, List<Unanswered>> unanswered = new TreeMap<>();
        for (Entry entry : start.entries()) {
            if (entry.seq() == Entry.UNKNOWN) {
                unanswered.computeIfAbsent(entry.client(), c -> new ArrayList<>())
                        .add(new Unanswered(entry.client(), entry.index(), entry.command()));
            } else {
                answered.add(entry.op());
            }
        }
        return explain(state, answered, List.copyOf(unanswered.values()), through, times, effects, after);
    }

    private record Node(State state, int[] next, Node before, Op added) {
    }

    private CrashHistory() {
    }

    /**
     * @param start the state the crashed server had started in
     * @param answered commands whose reply was released
     * @param unanswered each client's other commands, in order
     * @param through the last seq the restarted server has
     * @param times the time of each record in the log
     * @param effects what each record from seq 1 on changes; null only for a history made by hand that is not about the records
     * @param after what was read right after the restart, before any new write
     */
    static Outcome explain(State start, List<Op> answered, List<List<Unanswered>> unanswered, long through, Map<Long, Long> times,
            TreeMap<Long, List<Effect>> effects, List<Op> after) {
        List<String> problems = new ArrayList<>();
        TreeMap<Long, Op> known = new TreeMap<>();
        TreeMap<Long, List<Op>> reads = new TreeMap<>();
        for (Op op : answered) {
            if (op.seq() > through) {
                problems.add(op + ": acknowledged, but the log ends at seq " + through);
            } else if (op.seq() != 0) {
                known.put(op.seq(), op);
                if (!Long.valueOf(op.time()).equals(times.get(op.seq()))) {
                    problems.add(op + ": the log's record has the time " + times.get(op.seq()));
                }
            } else if (op.received() != null) {
                // A read never shows a write that is not committed, so at a later position it saw the same.
                Op read = new Op(op.client(), op.index(), op.command(), op.received(), 0, Math.min(op.position(), through), op.time());
                reads.computeIfAbsent(read.position(), p -> new ArrayList<>()).add(read);
            }
        }
        after.forEach(op -> reads.computeIfAbsent(op.position(), p -> new ArrayList<>()).add(op));
        long time = Long.MIN_VALUE;
        for (Map.Entry<Long, Long> record : new TreeMap<>(times).entrySet()) {
            if (record.getValue() < time) {
                problems.add("record times go back at seq " + record.getKey() + ": " + record.getValue() + " after " + time);
            }
            time = record.getValue();
        }
        if (!problems.isEmpty()) {
            return new Outcome(problems, List.of(), start, 0);
        }
        long[] lastKnown = new long[unanswered.size()]; // a client's unanswered commands came after its answered ones
        for (int c = 0; c < lastKnown.length; c++) {
            int client = unanswered.get(c).isEmpty() ? -1 : unanswered.get(c).getFirst().client();
            lastKnown[c] = answered.stream().filter(op -> op.client() == client).mapToLong(Op::position).max().orElse(0);
        }

        ExpectedRecord expected = new ExpectedRecord();
        if (effects != null) {
            effects.headMap(start.seq(), true).values().forEach(expected::passed);
        }
        List<Node> nodes = fitting(List.of(new Node(start, new int[unanswered.size()], null, null)),
                reads.getOrDefault(start.seq(), List.of()), problems);
        for (long seq = start.seq() + 1; seq <= through && !nodes.isEmpty(); seq++) {
            List<Node> next = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            problems.clear();
            Op answer = known.get(seq);
            List<Effect> record = effects == null ? null : effects.getOrDefault(seq, List.of());
            for (Node node : nodes) {
                if (answer != null) {
                    add(node, answer, node.next(), expected, record, next, seen, problems);
                    continue;
                }
                for (int c = 0; c < lastKnown.length; c++) {
                    if (seq <= lastKnown[c]) {
                        continue;
                    }
                    for (int i = node.next()[c]; i < unanswered.get(c).size(); i++) {
                        Unanswered u = unanswered.get(c).get(i);
                        if (isWrite(u.command())) {
                            int[] used = node.next().clone();
                            used[c] = i + 1;
                            add(node, new Op(u.client(), u.index(), u.command(), null, seq, seq, times.get(seq)), used, expected, record, next, seen,
                                    problems);
                        }
                        if (alwaysHasASeq(u.command())) {
                            break; // it cannot be passed over
                        }
                    }
                }
            }
            if (next.size() > MOST_STATES) {
                throw new AssertionError(next.size() + " possible states at seq " + seq);
            }
            if (next.isEmpty()) {
                problems.addFirst("seq " + seq + " of " + through + " cannot be explained"
                        + (answer == null ? " by any command without a reply: " + unanswered : "")
                        + (record == null ? "" : "; the log's record is " + ExpectedRecord.text(record)));
            }
            if (record != null) {
                expected.passed(record);
            }
            nodes = fitting(next, reads.getOrDefault(seq, List.of()), problems);
        }
        if (nodes.isEmpty()) {
            return new Outcome(List.copyOf(new LinkedHashSet<>(problems)), List.of(), start, 0);
        }
        List<Op> ops = new ArrayList<>();
        for (Node n = nodes.getFirst(); n.added() != null; n = n.before()) {
            ops.add(n.added());
        }
        int found = (int) ops.stream().filter(op -> !known.containsKey(op.seq())).count();
        reads.values().forEach(ops::addAll);
        ops.sort(java.util.Comparator.comparingInt(Op::client).thenComparingInt(Op::index));
        State end = nodes.getFirst().state();
        // Once more as a whole: also the order of times and positions.
        return new Outcome(HistoryChecker.checkPart(start, ops).problems(), ops, end, found);
    }

    private static void add(Node node, Op write, int[] used, ExpectedRecord expected, List<Effect> record, List<Node> next, Set<String> seen,
            List<String> problems) {
        Part part = HistoryChecker.checkPart(node.state(), List.of(write));
        String difference = record == null || !part.problems().isEmpty() ? null
                : expected.difference(record, write, node.state().entries(), part.end().entries());
        if (!part.problems().isEmpty()) {
            problems.addAll(part.problems());
        } else if (difference != null) {
            problems.add(difference);
        } else if (seen.add(Arrays.toString(used) + part.end().text())) {
            next.add(new Node(part.end(), used, node, write));
        }
    }

    private static List<Node> fitting(List<Node> nodes, List<Op> reads, List<String> problems) {
        List<Node> fit = new ArrayList<>();
        List<String> wrong = new ArrayList<>();
        for (Node node : nodes) {
            List<String> found = new ArrayList<>();
            for (Op read : reads) {
                found.addAll(HistoryChecker.checkPart(node.state(), List.of(read)).problems());
            }
            if (found.isEmpty()) {
                fit.add(node);
            }
            wrong.addAll(found);
        }
        if (fit.isEmpty()) {
            problems.addAll(wrong);
        }
        return fit;
    }

    private static boolean isWrite(Command command) {
        return switch (command) {
            case Command.Set s -> true;
            case Command.Mset m -> true;
            case Command.Del d -> true;
            case Command.Expire x -> true;
            case Command.Persist p -> true;
            case Command.Incr i -> true;
            case Command.Push p -> true;
            case Command.Pop p -> true;
            case Command.HashSet h -> true;
            case Command.HashDelete h -> true;
            default -> false;
        };
    }

    /** Other writes get none if they change nothing. */
    private static boolean alwaysHasASeq(Command command) {
        return command instanceof Command.Mset || command instanceof Command.Set s && s.condition() == Command.Condition.ALWAYS;
    }
}
