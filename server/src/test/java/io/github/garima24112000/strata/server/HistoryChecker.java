package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorValue;
import io.github.garima24112000.strata.protocol.IntegerValue;
import io.github.garima24112000.strata.protocol.NullBulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.protocol.SimpleString;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Checks a recorded history against ADR-003: every reply a client received must be what a
 * sequential execution in seq order, with the failure point applied, gives at that command's
 * position. The history is rebuilt from each command's seq (writes) and position (everything
 * else); no timing is used. It is the start of Section 7's history checker, and is reusable:
 * a history is just a list of {@link Op}s.
 *
 * <p>What it checks:
 * <ul>
 *   <li>the seqs of the writes are exactly 1..L, each once, and a write's position is its seq;
 *   <li>on each client, positions never decrease;
 *   <li>a write before the failure point F gets its success result computed on the state just
 *       before it; a write at or after F gets {@code -UNCERTAIN}; a write without a seq got
 *       {@code -READONLY} (only possible after a failure) or changed nothing;
 *   <li>a read at position p returns the state at p; if what it read was last written at or after
 *       F, it may only be {@code -UNCERTAIN} or the state at F - 1 (a read served in read-only
 *       mode): never a value written at or after F.
 * </ul>
 */
final class HistoryChecker {

    /**
     * One command as the client saw it.
     *
     * @param client who sent it
     * @param index its place among that client's commands
     * @param command what was sent, decoded
     * @param received the reply the client received
     * @param seq the write's seq, or 0
     * @param position the command's position (ADR-003, section 1)
     */
    record Op(int client, int index, Command command, Result received, long seq, long position) {
    }

    private final List<Op> ops;
    private final long failure;
    private final List<String> problems = new ArrayList<>();
    /** states.get(s) = the state after writes 1..s. */
    private final List<Map<Key, byte[]>> states = new ArrayList<>();
    /** Per key: the seqs of the writes that changed it, in order. */
    private final Map<Key, TreeMap<Long, Boolean>> writesTo = new HashMap<>();

    private HistoryChecker(List<Op> ops, long failure) {
        this.ops = ops;
        this.failure = failure;
    }

    /** The problems found; empty if the history is valid. {@code failure} is F, or 0 for none. */
    static List<String> check(List<Op> ops, long failure) {
        HistoryChecker c = new HistoryChecker(ops, failure);
        c.run();
        return c.problems;
    }

    private void run() {
        TreeMap<Long, Op> writes = new TreeMap<>();
        for (Op op : ops) {
            if (op.seq() != 0) {
                if (writes.put(op.seq(), op) != null) {
                    problems.add("seq " + op.seq() + " assigned twice");
                }
                if (op.position() != op.seq()) {
                    problems.add(op + ": a write's position must be its seq");
                }
            }
        }
        long last = writes.isEmpty() ? 0 : writes.lastKey();
        if (writes.size() != last) {
            problems.add("seqs are not exactly 1.." + last + ": " + writes.keySet());
            return; // without exact seqs there is no sequential execution to compare with
        }
        Map<Key, byte[]> state = new HashMap<>();
        states.add(Map.copyOf(state));
        for (Op w : writes.values()) {
            for (Key k : touched(w.command(), state)) {
                writesTo.computeIfAbsent(k, x -> new TreeMap<>()).put(w.seq(), true);
            }
            apply(w.command(), state);
            states.add(new HashMap<>(state));
        }
        Map<Integer, Long> lastPosition = new HashMap<>();
        for (Op op : ops) {
            Long before = lastPosition.put(op.client(), op.position());
            if (before != null && op.position() < before) {
                problems.add(op + ": position went back from " + before);
            }
            if (op.position() > last) {
                problems.add(op + ": position past the last seq " + last);
                continue;
            }
            check(op);
        }
    }

    private void check(Op op) {
        Set<Result> allowed = new LinkedHashSet<>();
        switch (op.command()) {
            case Command.Ping p -> allowed.add(p.message() == null ? Result.PONG : new Result.Bulk(p.message()));
            case Command.Echo e -> allowed.add(new Result.Bulk(e.message()));
            case Command.Quit q -> allowed.add(Result.OK);
            case Command.Reject r -> allowed.add(new Result.Err(r.error()));
            case Command.Set s -> allowed.addAll(write(op, Result.OK));
            case Command.Del d -> {
                if (op.seq() != 0) {
                    Set<Key> distinct = new HashSet<>(d.keys());
                    long present = distinct.stream().filter(k -> states.get((int) op.seq() - 1).containsKey(k)).count();
                    allowed.addAll(write(op, new Result.Int(present)));
                } else {
                    if (failure != 0) {
                        allowed.add(readOnly());
                    }
                    allowed.addAll(read(op, d.keys(), state -> {
                        boolean any = d.keys().stream().anyMatch(state::containsKey);
                        return any ? null : new Result.Int(0); // a DEL without a seq changed nothing
                    }));
                }
            }
            case Command.Get g -> allowed.addAll(read(op, List.of(g.key()), state -> {
                byte[] v = state.get(g.key());
                return v == null ? Result.NIL : new Result.Bulk(v);
            }));
            case Command.Exists x -> allowed.addAll(read(op, x.keys(),
                    state -> new Result.Int(x.keys().stream().filter(state::containsKey).count())));
        }
        allowed.remove(null);
        if (!allowed.contains(op.received())) {
            problems.add("client " + op.client() + " command " + op.index() + " " + describe(op.command()) + " at seq "
                    + op.seq() + ", position " + op.position() + ": received " + op.received() + ", expected one of " + allowed);
        }
    }

    private List<Result> write(Op op, Result success) {
        if (op.seq() == 0) {
            return failure != 0 ? List.of(readOnly()) : List.of();
        }
        if (failure != 0 && op.seq() >= failure) {
            return List.of(new Result.Err("UNCERTAIN persistence failed at seq " + failure
                    + "; the outcome of this write is unknown"));
        }
        return List.of(success);
    }

    private interface Eval {
        Result on(Map<Key, byte[]> state);
    }

    private List<Result> read(Op op, List<Key> keys, Eval eval) {
        long dependency = 0;
        for (Key k : keys) {
            TreeMap<Long, Boolean> w = writesTo.get(k);
            Long seq = w == null ? null : w.floorKey(op.position());
            if (seq != null) {
                dependency = Math.max(dependency, seq);
            }
        }
        if (failure != 0 && dependency >= failure) {
            List<Result> r = new ArrayList<>();
            r.add(new Result.Err("UNCERTAIN persistence failed at seq " + failure
                    + "; this reply depended on a write at or after it"));
            r.add(eval.on(states.get((int) failure - 1))); // served in read-only mode
            return r;
        }
        List<Result> r = new ArrayList<>();
        r.add(eval.on(states.get((int) op.position())));
        return r;
    }

    private Result readOnly() {
        return new Result.Err("READONLY persistence failed at seq " + failure + "; no writes are accepted until restart");
    }

    private static List<Key> touched(Command c, Map<Key, byte[]> state) {
        return switch (c) {
            case Command.Set s -> List.of(s.key());
            case Command.Del d -> d.keys().stream().distinct().filter(state::containsKey).toList();
            default -> throw new IllegalArgumentException("not a write: " + c);
        };
    }

    private static void apply(Command c, Map<Key, byte[]> state) {
        switch (c) {
            case Command.Set s -> state.put(s.key(), s.value());
            case Command.Del d -> d.keys().forEach(state::remove);
            default -> throw new IllegalArgumentException("not a write: " + c);
        }
    }

    /** A reply as the client received it, in engine terms. */
    static Result toResult(RespValue v) {
        return switch (v) {
            case SimpleString s -> new Result.Status(new String(s.toByteArray(), StandardCharsets.ISO_8859_1));
            case ErrorValue e -> new Result.Err(new String(e.toByteArray(), StandardCharsets.ISO_8859_1));
            case BulkString b -> new Result.Bulk(b.toByteArray());
            case NullBulkString n -> Result.NIL;
            case IntegerValue i -> new Result.Int(i.value());
            default -> throw new IllegalArgumentException("unexpected reply " + v);
        };
    }

    static String describe(Command c) {
        return switch (c) {
            case Command.Set s -> "SET " + s.key() + " " + new String(s.value(), StandardCharsets.UTF_8);
            case Command.Get g -> "GET " + g.key();
            case Command.Del d -> "DEL " + d.keys();
            case Command.Exists x -> "EXISTS " + x.keys();
            case Command.Ping p -> "PING";
            case Command.Echo e -> "ECHO";
            case Command.Quit q -> "QUIT";
            case Command.Reject r -> "REJECT " + r.error();
        };
    }
}
