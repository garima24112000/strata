package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Expiry;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.engine.StrictInteger;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorValue;
import io.github.garima24112000.strata.protocol.IntegerValue;
import io.github.garima24112000.strata.protocol.NullArray;
import io.github.garima24112000.strata.protocol.NullBulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.protocol.SimpleString;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Checks a recorded history against ADR-003 and ADR-009: every reply a client received must be
 * what a sequential execution in seq order, with the failure point applied, gives at that command's
 * position and time. The history is rebuilt from each command's seq (writes), position (everything
 * else) and executor time; no client-side timing is used. It is the start of Section 7's history
 * checker, and is reusable: a history is just a list of {@link Op}s.
 *
 * <p>The state is per key (a string, a list of elements or a hash, and an expiry). A write resolves a relative time with its own time; a
 * command at (p, t) is judged on the state after writes 1..p with every value expired at t removed
 * (ADR-009, section 1).
 *
 * <p>What it checks:
 * <ul>
 *   <li>the seqs of the writes are exactly 1..L, each once, and a write's position is its seq;
 *   <li>on each client, positions never decrease, and in execution order (position, a write before
 *       the other commands at its position, then each client's order) times never decrease;
 *   <li>a write before the failure point F gets its success result computed on the state just
 *       before it at its time; a write at or after F gets {@code -UNCERTAIN}; a write-class command
 *       without a seq got {@code -READONLY} (only after a failure), or the model says it changes
 *       nothing at its (p, t) ({@code NX}/{@code XX} not met, absent key, nothing to persist, an
 *       expiry out of range, a counter whose value is not an integer or whose result overflows);
 *       conversely a write with a seq must change something;
 *   <li>a counter's result is computed from the value at its own position and time, and its new
 *       value keeps that value's expiry;
 *   <li>a read at (p, t) returns the state at (p, t); if a key it consulted was last written at or
 *       after F (whether or not that write has expired by t), it may only be {@code -UNCERTAIN} or
 *       the state at (F - 1, t) (a read served in read-only mode): never a value, or an absence,
 *       produced by a write at or after F. An {@code MGET} is one read of all its keys at one (p, t);
 *   <li>a hash command is judged on the whole hash at its position, so an {@code HGETALL} that mixes two
 *       positions matches neither; its pairs are compared as a set, a field given twice being an error;
 *   <li>a push, a pop and {@code LRANGE} are judged on the whole list at their position (ADR-010), and
 *       {@code -WRONGTYPE} is a fact about the value found there, so it depends on that value's write;
 *   <li>{@code DBSIZE} depends on every write at or below its position; it lies between the live keys and the
 *       live plus expired keys there, because the history does not say when an expired key was removed;
 *   <li>{@code INFO} shows its own position as the last assigned seq, a commit point C at or below it (F - 1
 *       once it reports the failure), and the keys of the state at C: committed state, never a pending write;
 *   <li>counted over the whole history, whatever the states say: no element is returned by more pops
 *       than the number of times it was pushed.
 * </ul>
 */
final class HistoryChecker {

    /**
     * One command as the client saw it.
     *
     * @param client who sent it
     * @param index its place among that client's commands
     * @param command what was sent, decoded
     * @param received the reply the client received; null if its connection ended first, so that only the seq is known
     * @param seq the write's seq, or 0
     * @param position the command's position (ADR-003, section 1)
     * @param time the command's executor time (ADR-009, section 1)
     */
    record Op(int client, int index, Command command, Result received, long seq, long position, long time) {
        /** A command whose time does not matter (no expiry involved): time 0. */
        Op(int client, int index, Command command, Result received, long seq, long position) {
            this(client, index, command, received, seq, position, 0);
        }
    }

    /** A key's state: a string, a list's elements or a hash's fields (the others are null), and the expiry. */
    private record KeyState(byte[] value, List<byte[]> list, TreeMap<Key, byte[]> hash, long at) {
        KeyState(byte[] value, long at) {
            this(value, null, null, at);
        }

        KeyState(List<byte[]> list, long at) {
            this(null, list, null, at);
        }

        KeyState(TreeMap<Key, byte[]> hash, long at) {
            this(null, null, hash, at);
        }

        KeyState withExpiry(long newAt) {
            return new KeyState(value, list, hash, newAt);
        }
    }

    /** The version of a key that a write removed. */
    private static final KeyState GONE = new KeyState((byte[]) null, Expiry.NONE);

    private final List<String> problems = new ArrayList<>();
    /** Per key: what each write that touched it left, by seq. Expired entries are kept: expiry is judged per read. */
    private final Map<Key, TreeMap<Long, KeyState>> versions = new HashMap<>();
    /** The last seq so far, and the state there. */
    private long last;
    private final Map<Key, KeyState> current;
    /** No command of the start that is checked may have an earlier time. */
    private long earliestTime = Long.MIN_VALUE;
    /** The commands of the start that is checked, and its failure point or 0. */
    private List<Op> ops = List.of();
    private long failure;

    private HistoryChecker(State start) {
        last = start.seq();
        current = new HashMap<>(start.entries());
        current.forEach((key, entry) -> versions.computeIfAbsent(key, k -> new TreeMap<>()).put(last, entry));
    }

    /** The state at one seq, looked up key by key. Valid as long as no version is taken away. */
    private final class StateAt extends AbstractMap<Key, KeyState> {
        private final long seq;

        private StateAt(long seq) {
            this.seq = seq;
        }

        @Override
        public KeyState get(Object key) {
            TreeMap<Long, KeyState> of = versions.get(key);
            Map.Entry<Long, KeyState> version = of == null ? null : of.floorEntry(seq);
            return version == null || version.getValue() == GONE ? null : version.getValue();
        }

        @Override
        public Set<Map.Entry<Key, KeyState>> entrySet() {
            Map<Key, KeyState> all = new HashMap<>();
            for (Key key : versions.keySet()) {
                KeyState entry = get(key);
                if (entry != null) {
                    all.put(key, entry);
                }
            }
            return all.entrySet();
        }
    }

    /** The state after the writes 1 to {@code seq}, expired entries included. */
    record State(long seq, Map<Key, KeyState> entries) {
        static final State EMPTY = new State(0, Map.of());

        /** Equal for two states exactly if no later command can tell them apart. */
        String text() {
            StringBuilder text = new StringBuilder();
            new TreeMap<>(entries).forEach((key, e) -> {
                text.append(key).append('@').append(e.at()).append('=');
                if (e.value() != null) {
                    text.append(Key.of(e.value()));
                } else if (e.list() != null) {
                    text.append(e.list().stream().map(Key::of).toList());
                } else {
                    e.hash().forEach((field, value) -> text.append('{').append(field).append(':').append(Key.of(value)).append('}'));
                }
                text.append(' ');
            });
            return text.toString();
        }
    }

    /** What is wrong with a part of a history that starts in {@code start}; and the state after it. */
    record Part(List<String> problems, State end) {
    }

    /**
     * Checks a part of a history without a failure. Its first write has the seq after {@code start}'s, and no command in it
     * has an earlier position. Pops are not compared with pushes, which may be in an earlier part.
     */
    static Part checkPart(State start, List<Op> ops) {
        HistoryChecker c = new HistoryChecker(start);
        c.run(ops, 0);
        return new Part(c.problems, new State(c.last, Map.copyOf(c.current)));
    }

    private Map<Key, KeyState> state(long seq) {
        return new StateAt(seq);
    }

    /** The problems found; empty if the history is valid. {@code failure} is F, or 0 for none. */
    static List<String> check(List<Op> ops, long failure) {
        HistoryChecker c = new HistoryChecker(State.EMPTY);
        if (c.run(ops, failure)) {
            c.checkPops(ops);
        }
        return c.problems;
    }

    /** Checks the commands of one start, which go on from {@link #last}. False if the seqs have gaps: then nothing else was checked. */
    private boolean run(List<Op> ops, long failure) {
        this.ops = ops;
        this.failure = failure;
        long first = last;
        TreeMap<Long, Op> writes = new TreeMap<>();
        for (Op op : ops) {
            if (op.seq() != 0) {
                if (!op.command().writeClass()) {
                    problems.add(op + ": this command never writes, so it can have no seq");
                    return false;
                }
                if (writes.put(op.seq(), op) != null) {
                    problems.add("seq " + op.seq() + " assigned twice");
                }
                if (op.position() != op.seq()) {
                    problems.add(op + ": a write's position must be its seq");
                }
            }
        }
        long end = writes.isEmpty() ? first : writes.lastKey();
        if (writes.size() != end - first || !writes.isEmpty() && writes.firstKey() <= first) {
            problems.add("seqs are not exactly " + (first + 1) + ".." + end + ": " + writes.keySet());
            return false; // without exact seqs there is no sequential execution to compare with
        }
        for (Op w : writes.values()) {
            String noChange = noChange(w, current);
            if (noChange != null) {
                problems.add(w + ": got a seq, but it changes nothing at its position and time (" + noChange + ")");
            }
            List<Key> touched = touched(w, current);
            apply(w, current);
            for (Key k : touched) {
                versions.computeIfAbsent(k, x -> new TreeMap<>()).put(w.seq(), current.getOrDefault(k, GONE));
            }
        }
        last = end;
        checkTimes();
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
            if (op.received() != null) {
                check(op);
            }
        }
        return true;
    }

    /** No element comes out of more pops than pushes put it in; independent of the rebuilt states. */
    private void checkPops(List<Op> ops) {
        Map<Key, Integer> left = new HashMap<>(); // an element's bytes, as a map key
        for (Op op : ops) {
            if (op.command() instanceof Command.Push p && op.seq() != 0) {
                for (byte[] e : p.elements()) {
                    left.merge(Key.of(e), 1, Integer::sum);
                }
            }
        }
        for (Op op : ops) {
            if (!(op.command() instanceof Command.Pop) || op.received() == null) {
                continue;
            }
            byte[][] popped = switch (op.received()) {
                case Result.Bulk b -> new byte[][] {b.value()};
                case Result.Array a -> a.values();
                default -> new byte[0][];
            };
            for (byte[] e : popped) {
                if (e != null && left.merge(Key.of(e), -1, Integer::sum) < 0) {
                    problems.add(op + ": element " + Key.of(e) + " was popped more often than it was pushed");
                }
            }
        }
    }

    /**
     * Times never decrease in execution order. Commands at a lower position executed earlier; at
     * one position the write executed first; each client's commands executed in its order.
     */
    private void checkTimes() {
        Map<Integer, Op> lastOfClient = new HashMap<>();
        for (Op op : ops) {
            Op before = lastOfClient.put(op.client(), op);
            if (before != null && op.time() < before.time()) {
                problems.add(op + ": time went back from " + before.time() + " on client " + op.client());
            }
        }
        List<Op> ordered = new ArrayList<>(ops);
        ordered.sort(Comparator.comparingLong(Op::position).thenComparing(op -> op.seq() == 0));
        long latestEarlier = earliestTime; // the latest time among commands that executed before this position
        long latestHere = Long.MIN_VALUE;
        long position = Long.MIN_VALUE;
        Op writeHere = null;
        for (Op op : ordered) {
            if (op.position() != position) {
                latestEarlier = Math.max(latestEarlier, latestHere);
                latestHere = Long.MIN_VALUE;
                position = op.position();
                writeHere = null;
            }
            long floor = writeHere == null ? latestEarlier : Math.max(latestEarlier, writeHere.time());
            if (op.time() < floor) {
                problems.add(op + ": time " + op.time() + " is before " + floor + ", the time of a command that executed earlier");
            }
            if (op.seq() != 0) {
                writeHere = op;
            }
            latestHere = Math.max(latestHere, op.time());
        }
    }

    private void check(Op op) {
        Set<Result> allowed = new LinkedHashSet<>();
        switch (op.command()) {
            case Command.Ping p -> allowed.add(p.message() == null ? Result.PONG : new Result.Bulk(p.message()));
            case Command.Echo e -> allowed.add(new Result.Bulk(e.message()));
            case Command.Quit q -> allowed.add(Result.OK);
            case Command.Reject r -> allowed.add(new Result.Err(r.error()));
            case Command.Set s -> set(op, s, allowed);
            case Command.Del d -> {
                if (op.seq() != 0) {
                    Map<Key, KeyState> before = state(op.seq() - 1);
                    long present = new HashSet<>(d.keys()).stream().filter(k -> live(before, k, op.time()) != null).count();
                    allowed.addAll(write(op, new Result.Int(present)));
                } else {
                    noSeq(op, allowed, d.keys(), (state, t) -> {
                        boolean any = d.keys().stream().anyMatch(k -> live(state, k, t) != null);
                        return any ? null : new Result.Int(0); // a DEL without a seq changed nothing
                    });
                }
            }
            case Command.Expire x -> expire(op, x, allowed);
            case Command.Persist p -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, new Result.Int(1)));
                } else {
                    noSeq(op, allowed, List.of(p.key()), (state, t) -> {
                        KeyState e = live(state, p.key(), t);
                        return e == null || e.at() == Expiry.NONE ? new Result.Int(0) : null;
                    });
                }
            }
            case Command.Incr c -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, incr(state(op.seq() - 1), c, op.time())));
                } else {
                    noSeq(op, allowed, List.of(c.key()), (state, t) -> {
                        Result r = incr(state, c, t);
                        return r instanceof Result.Err ? r : null; // without a seq it must have failed
                    });
                }
            }
            case Command.Push p -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, push(state(op.seq() - 1), p, op.time())));
                } else {
                    noSeq(op, allowed, List.of(p.key()), (state, t) -> push(state, p, t) instanceof Result.Err e ? e : null);
                }
            }
            case Command.Pop p -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, pop(state(op.seq() - 1), p, op.time())));
                } else {
                    noSeq(op, allowed, List.of(p.key()),
                            (state, t) -> popChangesNothing(state, p, t) ? pop(state, p, t) : null);
                }
            }
            case Command.ListRange r -> allowed.addAll(read(op, List.of(r.key()), (state, t) -> {
                KeyState e = live(state, r.key(), t);
                return e != null && e.list() == null ? WRONG_TYPE
                        : new Result.Array(range(e == null ? List.of() : e.list(), r.start(), r.stop()).toArray(byte[][]::new));
            }));
            case Command.ListLength n -> allowed.addAll(read(op, List.of(n.key()), (state, t) -> {
                KeyState e = live(state, n.key(), t);
                return e == null ? new Result.Int(0) : e.list() == null ? WRONG_TYPE : new Result.Int(e.list().size());
            }));
            case Command.HashSet s -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, hashSet(state(op.seq() - 1), s, op.time())));
                } else {
                    noSeq(op, allowed, List.of(s.key()), (state, t) -> hashSet(state, s, t) instanceof Result.Err e ? e : null);
                }
            }
            case Command.HashDelete d -> {
                if (op.seq() != 0) {
                    allowed.addAll(write(op, hashDelete(state(op.seq() - 1), d, op.time())));
                } else {
                    noSeq(op, allowed, List.of(d.key()), (state, t) -> {
                        Result r = hashDelete(state, d, t);
                        return r instanceof Result.Err || r.equals(new Result.Int(0)) ? r : null;
                    });
                }
            }
            case Command.HashGet g -> allowed.addAll(read(op, List.of(g.key()), (state, t) -> {
                KeyState e = live(state, g.key(), t);
                byte[] value = e == null || e.hash() == null ? null : e.hash().get(g.field());
                return e != null && e.hash() == null ? WRONG_TYPE : value == null ? Result.NIL : new Result.Bulk(value);
            }));
            case Command.HashGetAll g -> allowed.addAll(read(op, List.of(g.key()), (state, t) -> {
                KeyState e = live(state, g.key(), t);
                if (e != null && e.hash() == null) {
                    return WRONG_TYPE;
                }
                List<byte[]> all = new ArrayList<>();
                if (e != null) {
                    e.hash().forEach((field, value) -> {
                        all.add(field.toByteArray());
                        all.add(value);
                    });
                }
                return new Result.Array(all.toArray(byte[][]::new));
            }));
            case Command.HashLength n -> allowed.addAll(read(op, List.of(n.key()), (state, t) -> {
                KeyState e = live(state, n.key(), t);
                return e == null ? new Result.Int(0) : e.hash() == null ? WRONG_TYPE : new Result.Int(e.hash().size());
            }));
            case Command.DbSize d -> {
                dbSize(op);
                return;
            }
            case Command.Info i -> {
                info(op);
                return;
            }
            case Command.Mset m -> allowed.addAll(write(op, Result.OK)); // always a seq, like a plain SET
            case Command.Mget m -> allowed.addAll(read(op, m.keys(), (state, t) -> {
                byte[][] values = new byte[m.keys().size()][];
                for (int i = 0; i < values.length; i++) {
                    KeyState e = live(state, m.keys().get(i), t);
                    values[i] = e == null ? null : e.value();
                }
                return new Result.Array(values);
            }));
            case Command.Get g -> allowed.addAll(read(op, List.of(g.key()), (state, t) -> {
                KeyState e = live(state, g.key(), t);
                return e == null ? Result.NIL : e.value() == null ? WRONG_TYPE : new Result.Bulk(e.value());
            }));
            case Command.Exists x -> allowed.addAll(read(op, x.keys(),
                    (state, t) -> new Result.Int(x.keys().stream().filter(k -> live(state, k, t) != null).count())));
            case Command.Ttl tt -> allowed.addAll(read(op, List.of(tt.key()), (state, t) -> {
                KeyState e = live(state, tt.key(), t);
                if (e == null) {
                    return new Result.Int(-2);
                }
                if (e.at() == Expiry.NONE) {
                    return new Result.Int(-1);
                }
                long ms = e.at() - t;
                return new Result.Int(tt.unit() == Command.TimeUnit.MILLISECONDS ? ms : (ms + 500) / 1000);
            }));
        }
        allowed.remove(null);
        Result received = op.command() instanceof Command.HashGetAll ? inFieldOrder(op.received()) : op.received();
        if (!allowed.contains(received)) {
            problems.add("client " + op.client() + " command " + op.index() + " " + describe(op.command()) + " at seq "
                    + op.seq() + ", position " + op.position() + ", time " + op.time() + ": received " + op.received()
                    + ", expected one of " + allowed);
        }
    }

    /** Whether {@code n} may be the number of keys in {@code state} at {@code t}: expired ones may be counted or not. */
    private static boolean countsKeys(Map<Key, KeyState> state, long t, long n) {
        return state.keySet().stream().filter(k -> live(state, k, t) != null).count() <= n && n <= state.size();
    }

    private void dbSize(Op op) {
        boolean afterFailure = failure != 0 && op.position() >= failure;
        Map<Key, KeyState> state = state(afterFailure ? failure - 1 : op.position());
        Result uncertain = new Result.Err("UNCERTAIN persistence failed at seq " + failure
                + "; this reply depended on a write at or after it");
        if (op.received() instanceof Result.Int(long n) && countsKeys(state, op.time(), n)
                || afterFailure && op.received().equals(uncertain)) {
            return;
        }
        long live = state.keySet().stream().filter(k -> live(state, k, op.time()) != null).count();
        problems.add("client " + op.client() + " command " + op.index() + " DBSIZE at position " + op.position() + ", time "
                + op.time() + ": received " + op.received() + ", expected " + live + " to " + state.size()
                + (afterFailure ? ", or " + uncertain : ""));
    }

    private void info(Op op) {
        String where = "client " + op.client() + " command " + op.index() + " INFO at position " + op.position() + ": ";
        if (!(op.received() instanceof Result.Bulk(byte[] text))) {
            problems.add(where + "received " + op.received());
            return;
        }
        Map<String, String> fields = new HashMap<>();
        new String(text, StandardCharsets.UTF_8).lines().filter(l -> l.contains(":"))
                .forEach(l -> fields.put(l.substring(0, l.indexOf(':')), l.substring(l.indexOf(':') + 1)));
        if (!fields.keySet().containsAll(List.of("last_assigned_seq", "commit_point", "pending_writes", "failed_from_seq", "read_only"))) {
            problems.add(where + "it has no persistence fields: " + fields);
            return;
        }
        long last = Long.parseLong(fields.get("last_assigned_seq"));
        long commit = Long.parseLong(fields.get("commit_point"));
        long pending = Long.parseLong(fields.get("pending_writes"));
        long failed = Long.parseLong(fields.get("failed_from_seq"));
        boolean readOnly = fields.get("read_only").equals("1");
        if (last != op.position() || commit > last || (failed != 0 && failed != failure) || readOnly != (failed != 0)
                || pending != (readOnly ? 0 : last - commit) || (readOnly && commit != failure - 1)
                || (failure != 0 && commit >= failure)) {
            problems.add(where + "its persistence fields do not fit the history: " + fields);
            return;
        }
        String db0 = fields.getOrDefault("db0", "keys=0,expires=0"); // an empty database has no line
        long keys = Long.parseLong(db0.substring("keys=".length(), db0.indexOf(',')));
        if (!countsKeys(state(commit), op.time(), keys)) {
            problems.add(where + "it shows " + db0 + ", but " + state(commit).size()
                    + " keys, live or expired, are in the state at its commit point " + commit);
        }
    }

    private void set(Op op, Command.Set s, Set<Result> allowed) {
        if (op.seq() != 0) {
            allowed.addAll(write(op, Result.OK));
            return;
        }
        if (s.ttl() != 0 && !inRange(s.ttl(), s.unit(), op.time())) {
            allowed.add(new Result.Err("ERR invalid expire time in 'set' command"));
            if (failure != 0) {
                allowed.add(readOnly());
            }
            return;
        }
        if (s.condition() == Command.Condition.ALWAYS) {
            allowed.addAll(write(op, Result.OK)); // a plain SET always gets a seq: only READONLY is legal
            return;
        }
        noSeq(op, allowed, List.of(s.key()), (state, t) -> {
            boolean present = live(state, s.key(), t) != null;
            return present == (s.condition() == Command.Condition.NX) ? Result.NIL : null;
        });
    }

    private void expire(Op op, Command.Expire x, Set<Result> allowed) {
        if (!inRange(x.amount(), x.unit(), op.time())) {
            allowed.add(new Result.Err("ERR invalid expire time in '"
                    + (x.unit() == Command.TimeUnit.SECONDS ? "expire" : "pexpire") + "' command"));
            if (failure != 0) {
                allowed.add(readOnly());
            }
            return;
        }
        if (op.seq() != 0) {
            allowed.addAll(write(op, new Result.Int(1)));
            return;
        }
        noSeq(op, allowed, List.of(x.key()), (state, t) -> live(state, x.key(), t) == null ? new Result.Int(0) : null);
    }

    /**
     * A write-class command without a seq: {@code -READONLY} after a failure, or a no-op whose reply
     * is a read of what it consulted ({@code eval} returns null where the command would have written).
     */
    private void noSeq(Op op, Set<Result> allowed, List<Key> consulted, Eval eval) {
        if (failure != 0) {
            allowed.add(readOnly());
        }
        allowed.addAll(read(op, consulted, eval));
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
        Result on(Map<Key, KeyState> state, long time);
    }

    private List<Result> read(Op op, List<Key> keys, Eval eval) {
        long dependency = 0;
        for (Key k : keys) {
            TreeMap<Long, KeyState> w = versions.get(k);
            Long seq = w == null ? null : w.floorKey(op.position()); // expired or not
            if (seq != null) {
                dependency = Math.max(dependency, seq);
            }
        }
        List<Result> r = new ArrayList<>();
        if (failure != 0 && dependency >= failure) {
            r.add(new Result.Err("UNCERTAIN persistence failed at seq " + failure
                    + "; this reply depended on a write at or after it"));
            r.add(eval.on(state(failure - 1), op.time())); // served in read-only mode
            return r;
        }
        r.add(eval.on(state(op.position()), op.time()));
        return r;
    }

    private Result readOnly() {
        return new Result.Err("READONLY persistence failed at seq " + failure + "; no writes are accepted until restart");
    }

    /** The key's entry if it is live at {@code t}, else null. */
    private static KeyState live(Map<Key, KeyState> state, Key key, long t) {
        KeyState e = state.get(key);
        return e != null && Expiry.live(e.at(), t) ? e : null;
    }

    static final String NOT_AN_INTEGER = "ERR value is not an integer or out of range";
    static final String OVERFLOW = "ERR increment or decrement would overflow";

    /** A counter's reply on {@code state} at {@code t}: the new value, or the error (ADR-009, section 6). */
    private static Result incr(Map<Key, KeyState> state, Command.Incr c, long t) {
        KeyState e = live(state, c.key(), t);
        long current = 0;
        if (e != null && e.value() == null) {
            return WRONG_TYPE;
        }
        if (e != null) {
            if (!StrictInteger.isValid(e.value())) {
                return new Result.Err(NOT_AN_INTEGER);
            }
            current = StrictInteger.parse(e.value());
        }
        try {
            return new Result.Int(Math.addExact(current, c.by()));
        } catch (ArithmeticException overflow) {
            return new Result.Err(OVERFLOW);
        }
    }

    static final Result WRONG_TYPE = new Result.Err("WRONGTYPE Operation against a key holding the wrong kind of value");

    /** A push's reply on {@code state} at {@code t}: the new length, or the error (ADR-010, section 5). */
    private static Result push(Map<Key, KeyState> state, Command.Push p, long t) {
        KeyState e = live(state, p.key(), t);
        if (e != null && e.list() == null) {
            return WRONG_TYPE;
        }
        return new Result.Int((e == null ? 0 : e.list().size()) + p.elements().length);
    }

    /** What a pop removes from {@code list}, in pop order. */
    private static List<byte[]> popped(List<byte[]> list, Command.Pop p) {
        List<byte[]> order = p.left() ? list : list.reversed();
        return order.subList(0, (int) Math.min(order.size(), p.count() == Command.Pop.NO_COUNT ? 1 : p.count()));
    }

    /** A pop's reply on {@code state} at {@code t}. */
    private static Result pop(Map<Key, KeyState> state, Command.Pop p, long t) {
        KeyState e = live(state, p.key(), t);
        boolean counted = p.count() != Command.Pop.NO_COUNT;
        if (e == null) {
            return counted ? Result.NIL_ARRAY : Result.NIL;
        }
        if (e.list() == null) {
            return WRONG_TYPE;
        }
        List<byte[]> out = popped(e.list(), p);
        return counted ? new Result.Array(out.toArray(byte[][]::new)) : new Result.Bulk(out.get(0));
    }

    /** {@code HSET}'s reply on {@code state} at {@code t}: how many fields it adds, or the error. */
    private static Result hashSet(Map<Key, KeyState> state, Command.HashSet s, long t) {
        KeyState e = live(state, s.key(), t);
        if (e != null && e.hash() == null) {
            return WRONG_TYPE;
        }
        Set<Key> added = new HashSet<>(List.of(s.fields()));
        if (e != null) {
            added.removeAll(e.hash().keySet());
        }
        return new Result.Int(added.size());
    }

    /** {@code HDEL}'s reply on {@code state} at {@code t}: how many fields it removes, or the error. */
    private static Result hashDelete(Map<Key, KeyState> state, Command.HashDelete d, long t) {
        KeyState e = live(state, d.key(), t);
        if (e != null && e.hash() == null) {
            return WRONG_TYPE;
        }
        Set<Key> removed = new HashSet<>(d.fields());
        removed.retainAll(e == null ? Set.of() : e.hash().keySet());
        return new Result.Int(removed.size());
    }

    /** {@code HGETALL}'s reply with its pairs sorted by field; anything that is not a set of pairs stays as it is. */
    private static Result inFieldOrder(Result received) {
        if (!(received instanceof Result.Array a) || a.size() % 2 != 0) {
            return received;
        }
        TreeMap<Key, byte[]> pairs = new TreeMap<>();
        for (int i = 0; i < a.size(); i += 2) {
            if (a.values()[i] == null || pairs.put(Key.of(a.values()[i]), a.values()[i + 1]) != null) {
                return received; // a nil field, or one given twice
            }
        }
        List<byte[]> all = new ArrayList<>();
        pairs.forEach((field, value) -> {
            all.add(field.toByteArray());
            all.add(value);
        });
        return new Result.Array(all.toArray(byte[][]::new));
    }

    private static boolean popChangesNothing(Map<Key, KeyState> state, Command.Pop p, long t) {
        KeyState e = live(state, p.key(), t);
        return e == null || e.list() == null || p.count() == 0;
    }

    /** {@code LRANGE}: the elements whose place lies between the two ends, negative ones counted from the end. */
    private static List<byte[]> range(List<byte[]> list, long start, long stop) {
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (i >= (start < 0 ? start + list.size() : start) && i <= (stop < 0 ? stop + list.size() : stop)) {
                out.add(list.get(i));
            }
        }
        return out;
    }

    private static boolean inRange(long amount, Command.TimeUnit unit, long now) {
        long ms = amount;
        if (unit == Command.TimeUnit.SECONDS) {
            if (amount > Long.MAX_VALUE / 1000 || amount < Long.MIN_VALUE / 1000) {
                return false;
            }
            ms = amount * 1000;
        }
        return ms <= Long.MAX_VALUE - now;
    }

    private static long at(long amount, Command.TimeUnit unit, long now) {
        return now + (unit == Command.TimeUnit.SECONDS ? amount * 1000 : amount);
    }

    /**
     * Why a write-class command changes nothing on {@code state} (the state before it) at its own
     * time, or null if it changes something. Such a command must get no seq (ADR-003, section 1;
     * ADR-009, section 2c).
     */
    private static String noChange(Op w, Map<Key, KeyState> state) {
        long t = w.time();
        return switch (w.command()) {
            case Command.Set s -> {
                if (s.ttl() != 0 && !inRange(s.ttl(), s.unit(), t)) {
                    yield "its expiry is out of range";
                }
                boolean present = live(state, s.key(), t) != null;
                if (s.condition() == Command.Condition.NX && present) {
                    yield "NX on a live key";
                }
                yield s.condition() == Command.Condition.XX && !present ? "XX on an absent key" : null;
            }
            case Command.Expire x -> !inRange(x.amount(), x.unit(), t) ? "its expiry is out of range"
                    : live(state, x.key(), t) == null ? "the key is absent" : null;
            case Command.Persist p -> {
                KeyState e = live(state, p.key(), t);
                yield e == null || e.at() == Expiry.NONE ? "nothing to persist" : null;
            }
            case Command.Del d -> d.keys().stream().anyMatch(k -> live(state, k, t) != null) ? null : "no key is present";
            case Command.Incr c -> incr(state, c, t) instanceof Result.Err err ? "the counter fails: " + err.text() : null;
            case Command.Push p -> push(state, p, t) instanceof Result.Err ? "the key holds another type" : null;
            case Command.Pop p -> popChangesNothing(state, p, t) ? "there is nothing to pop" : null;
            case Command.HashSet s -> hashSet(state, s, t) instanceof Result.Err ? "the key holds another type" : null;
            case Command.HashDelete d -> hashDelete(state, d, t) instanceof Result.Int(long n) && n > 0 ? null : "no field to remove";
            default -> null;
        };
    }

    /** The keys a write with a seq changed, on the state before it. */
    private static List<Key> touched(Op w, Map<Key, KeyState> state) {
        return switch (w.command()) {
            case Command.Set s -> List.of(s.key());
            case Command.Expire x -> List.of(x.key());
            case Command.Persist p -> List.of(p.key());
            case Command.Incr c -> List.of(c.key());
            case Command.Push p -> List.of(p.key());
            case Command.Pop p -> List.of(p.key());
            case Command.HashSet s -> List.of(s.key());
            case Command.HashDelete d -> List.of(d.key());
            case Command.Mset m -> m.pairs().stream().map(Command.Mset.Pair::key).distinct().toList();
            case Command.Del d -> d.keys().stream().distinct().filter(k -> live(state, k, w.time()) != null).toList();
            default -> throw new IllegalArgumentException("not a write: " + w.command());
        };
    }

    /** Applies a write with a seq at its own time (relative times resolve with the write's time). */
    private static void apply(Op w, Map<Key, KeyState> state) {
        switch (w.command()) {
            case Command.Set s -> state.put(s.key(), new KeyState(s.value(),
                    s.ttl() == 0 ? Expiry.NONE : at(s.ttl(), s.unit(), w.time())));
            case Command.Del d -> d.keys().forEach(k -> {
                if (live(state, k, w.time()) != null) { // an expired key is absent to DEL, and may still be counted
                    state.remove(k);
                }
            });
            case Command.Mset m -> m.pairs().forEach(p -> state.put(p.key(), new KeyState(p.value(), Expiry.NONE))); // the last value wins
            case Command.Expire x -> {
                long at = at(x.amount(), x.unit(), w.time());
                KeyState e = state.get(x.key());
                if (at <= w.time()) {
                    state.remove(x.key());
                } else if (e != null) {
                    state.put(x.key(), e.withExpiry(at));
                }
            }
            case Command.Persist p -> {
                KeyState e = state.get(p.key());
                if (e != null) {
                    state.put(p.key(), e.withExpiry(Expiry.NONE));
                }
            }
            case Command.Incr c -> {
                KeyState e = live(state, c.key(), w.time());
                if (!(incr(state, c, w.time()) instanceof Result.Int(long value))) {
                    return; // the model says it fails, so it changes nothing; noChange reported its seq
                }
                state.put(c.key(), new KeyState(Long.toString(value).getBytes(StandardCharsets.US_ASCII),
                        e == null ? Expiry.NONE : e.at())); // the expiry is kept
            }
            case Command.Push p -> {
                KeyState e = live(state, p.key(), w.time());
                if (e != null && e.list() == null) {
                    return; // noChange reported its seq
                }
                List<byte[]> list = new ArrayList<>(e == null ? List.of() : e.list());
                for (byte[] element : p.elements()) {
                    list.add(p.left() ? 0 : list.size(), element);
                }
                state.put(p.key(), new KeyState(list, e == null ? Expiry.NONE : e.at()));
            }
            case Command.Pop p -> {
                if (popChangesNothing(state, p, w.time())) {
                    return; // noChange reported its seq
                }
                KeyState e = state.get(p.key());
                int n = popped(e.list(), p).size();
                int size = e.list().size();
                List<byte[]> rest = new ArrayList<>(p.left() ? e.list().subList(n, size) : e.list().subList(0, size - n));
                if (rest.isEmpty()) {
                    state.remove(p.key()); // the pop that empties a list deletes the key
                } else {
                    state.put(p.key(), new KeyState(rest, e.at()));
                }
            }
            case Command.HashSet s -> {
                KeyState e = live(state, s.key(), w.time());
                if (e != null && e.hash() == null) {
                    return; // noChange reported its seq
                }
                TreeMap<Key, byte[]> hash = new TreeMap<>(e == null ? Map.of() : e.hash());
                for (int i = 0; i < s.fields().length; i++) {
                    hash.put(s.fields()[i], s.values()[i]); // the last value wins
                }
                state.put(s.key(), new KeyState(hash, e == null ? Expiry.NONE : e.at()));
            }
            case Command.HashDelete d -> {
                KeyState e = live(state, d.key(), w.time());
                if (e == null || e.hash() == null) {
                    return; // noChange reported its seq
                }
                TreeMap<Key, byte[]> hash = new TreeMap<>(e.hash());
                d.fields().forEach(hash::remove);
                if (hash.isEmpty()) {
                    state.remove(d.key()); // the last field takes the key with it
                } else {
                    state.put(d.key(), new KeyState(hash, e.at()));
                }
            }
            default -> throw new IllegalArgumentException("not a write: " + w.command());
        }
    }

    /** A reply as the client received it, in engine terms. */
    static Result toResult(RespValue v) {
        return switch (v) {
            case SimpleString s -> new Result.Status(new String(s.toByteArray(), StandardCharsets.ISO_8859_1));
            case ErrorValue e -> new Result.Err(new String(e.toByteArray(), StandardCharsets.ISO_8859_1));
            case BulkString b -> new Result.Bulk(b.toByteArray());
            case NullBulkString n -> Result.NIL;
            case NullArray n -> Result.NIL_ARRAY;
            case IntegerValue i -> new Result.Int(i.value());
            case ArrayValue a -> {
                byte[][] values = new byte[a.size()][];
                for (int i = 0; i < values.length; i++) {
                    RespValue element = a.elements().get(i);
                    values[i] = switch (element) {
                        case BulkString b -> b.toByteArray();
                        case NullBulkString n -> null;
                        default -> throw new IllegalArgumentException("unexpected array element " + element);
                    };
                }
                yield new Result.Array(values);
            }
            default -> throw new IllegalArgumentException("unexpected reply " + v);
        };
    }

    static String describe(Command c) {
        return switch (c) {
            case Command.Set s -> "SET " + s.key() + " " + new String(s.value(), StandardCharsets.UTF_8)
                    + (s.condition() == Command.Condition.ALWAYS ? "" : " " + s.condition())
                    + (s.ttl() == 0 ? "" : (s.unit() == Command.TimeUnit.SECONDS ? " EX " : " PX ") + s.ttl());
            case Command.Get g -> "GET " + g.key();
            case Command.Del d -> "DEL " + d.keys();
            case Command.Exists x -> "EXISTS " + x.keys();
            case Command.Expire x -> (x.unit() == Command.TimeUnit.SECONDS ? "EXPIRE " : "PEXPIRE ") + x.key() + " " + x.amount();
            case Command.Persist p -> "PERSIST " + p.key();
            case Command.Ttl t -> (t.unit() == Command.TimeUnit.SECONDS ? "TTL " : "PTTL ") + t.key();
            case Command.Incr i -> "INCRBY " + i.key() + " " + i.by();
            case Command.Mget m -> "MGET " + m.keys();
            case Command.Mset m -> "MSET " + m.pairs().stream()
                    .map(p -> p.key() + " " + new String(p.value(), StandardCharsets.UTF_8)).toList();
            case Command.Push p -> (p.left() ? "LPUSH " : "RPUSH ") + p.key() + " "
                    + java.util.Arrays.stream(p.elements()).map(e -> new String(e, StandardCharsets.UTF_8)).toList();
            case Command.Pop p -> (p.left() ? "LPOP " : "RPOP ") + p.key() + (p.count() == Command.Pop.NO_COUNT ? "" : " " + p.count());
            case Command.ListRange r -> "LRANGE " + r.key() + " " + r.start() + " " + r.stop();
            case Command.ListLength n -> "LLEN " + n.key();
            case Command.HashSet s -> {
                StringBuilder b = new StringBuilder("HSET " + s.key());
                for (int i = 0; i < s.fields().length; i++) {
                    b.append(' ').append(s.fields()[i]).append(' ').append(new String(s.values()[i], StandardCharsets.UTF_8));
                }
                yield b.toString();
            }
            case Command.HashDelete d -> "HDEL " + d.key() + " " + d.fields();
            case Command.HashGet g -> "HGET " + g.key() + " " + g.field();
            case Command.HashGetAll g -> "HGETALL " + g.key();
            case Command.HashLength n -> "HLEN " + n.key();
            case Command.DbSize d -> "DBSIZE";
            case Command.Info i -> "INFO " + i.sections();
            case Command.Ping p -> "PING";
            case Command.Echo e -> "ECHO";
            case Command.Quit q -> "QUIT";
            case Command.Reject r -> "REJECT " + r.error();
        };
    }
}
