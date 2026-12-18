package io.github.garima24112000.strata.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A plain sequential model of ADR-003, written from the ADR's text (sections 1 to 6), not from the
 * engine. It shares no code or types with the engine: keys and values are strings, results are the
 * text a client would see, and the commit stage is "release through t" and "fail now".
 *
 * <p>Result text: {@code +OK}, {@code +PONG}, {@code $value}, {@code $nil}, {@code :n}, or {@code -}
 * followed by the error text of ADR-003, section 2.
 */
final class OrderingModel {

    /** What a client receives: the result text, the command's seq (0 if none) and its position. */
    record Out(String text, long seq, long position) {
    }

    /** A pending write: its seq, the session that sent it, and key to new value (null: delete). */
    private record Write(long seq, int session, Map<String, String> effects) {
    }

    private record Slot(String text, long dependency, long seq, long position) {
    }

    private record Seen(String value, long seq) {
    }

    // The state ADR-003, section 1 defines.
    final Map<String, String> committed = new TreeMap<>();
    private final List<Write> pending = new ArrayList<>();
    long last;
    long commit;
    long failure;
    private final List<ArrayDeque<Slot>> gates = new ArrayList<>();
    final List<List<Out>> sent = new ArrayList<>();

    // Coverage: what this script exercised.
    boolean sawFailure;
    boolean sawPendingDelete;
    boolean sawTwoPendingWritesToOneKey;
    boolean sawHeldReadOnOtherSession;

    OrderingModel(int sessions) {
        for (int i = 0; i < sessions; i++) {
            gates.add(new ArrayDeque<>());
            sent.add(new ArrayList<>());
        }
    }

    // ---- commands (section 2)

    void set(int session, String key, String value) {
        if (failure != 0) {
            add(session, new Slot("-READONLY persistence failed at seq " + failure + "; no writes are accepted until restart", 0, 0, last));
            return;
        }
        Map<String, String> effects = new LinkedHashMap<>();
        effects.put(key, value);
        long seq = write(session, effects);
        add(session, new Slot("+OK", seq, seq, seq));
    }

    void get(int session, String key) {
        Seen seen = see(key);
        noteRead(session, seen.seq());
        add(session, new Slot(seen.value() == null ? "$nil" : "$" + seen.value(), seen.seq(), 0, last));
    }

    void exists(int session, List<String> keys) {
        long count = 0;
        long dependency = 0;
        for (String key : keys) { // a key named twice counts twice
            Seen seen = see(key);
            count += seen.value() == null ? 0 : 1;
            dependency = Math.max(dependency, seen.seq());
        }
        noteRead(session, dependency);
        add(session, new Slot(":" + count, dependency, 0, last));
    }

    void del(int session, List<String> keys) {
        if (failure != 0) {
            add(session, new Slot("-READONLY persistence failed at seq " + failure + "; no writes are accepted until restart", 0, 0, last));
            return;
        }
        long dependency = 0;
        Map<String, String> effects = new LinkedHashMap<>();
        for (String key : new LinkedHashSet<>(keys)) { // a key named twice is deleted once
            Seen seen = see(key);
            dependency = Math.max(dependency, seen.seq());
            if (seen.value() != null) {
                effects.put(key, null);
            }
        }
        if (effects.isEmpty()) { // changes nothing: no seq, a read of what it saw
            noteRead(session, dependency);
            add(session, new Slot(":0", dependency, 0, last));
            return;
        }
        long seq = write(session, effects);
        add(session, new Slot(":" + effects.size(), seq, seq, seq));
    }

    void ping(int session) {
        add(session, new Slot("+PONG", 0, 0, last));
    }

    // ---- the commit stage (sections 5 and 6)

    /** "Committed through min(target, last)". Nothing after a failure. */
    void release(long target) {
        if (failure != 0) {
            return;
        }
        long t = Math.min(target, last);
        while (!pending.isEmpty() && pending.get(0).seq() <= t) {
            Write w = pending.remove(0);
            w.effects().forEach((k, v) -> {
                if (v == null) {
                    committed.remove(k);
                } else {
                    committed.put(k, v);
                }
            });
        }
        commit = Math.max(commit, t);
        releaseGates();
        observe();
    }

    /** "Failed from commit + 1"; at most once. */
    void fail() {
        if (failure != 0) {
            return;
        }
        failure = commit + 1;
        pending.clear();
        sawFailure = true;
        releaseGates();
    }

    // ---- views for comparison

    List<Long> pendingSeqs() {
        return pending.stream().map(Write::seq).toList();
    }

    /** Each key's latest pending write: key to "seq=value" (value "null" for a delete). */
    Map<String, String> overlay() {
        Map<String, String> latest = new TreeMap<>();
        for (Write w : pending) {
            w.effects().forEach((k, v) -> latest.put(k, w.seq() + "=" + v));
        }
        return latest;
    }

    int held(int session) {
        return gates.get(session).size();
    }

    // ---- internals

    private long write(int session, Map<String, String> effects) {
        long seq = ++last;
        pending.add(new Write(seq, session, effects));
        observe();
        return seq;
    }

    /** The latest pending write that touches the key, else committed state. */
    private Seen see(String key) {
        for (int i = pending.size() - 1; i >= 0; i--) {
            Write w = pending.get(i);
            if (w.effects().containsKey(key)) {
                return new Seen(w.effects().get(key), w.seq());
            }
        }
        return new Seen(committed.get(key), 0);
    }

    private void add(int session, Slot slot) {
        gates.get(session).addLast(slot);
        releaseGates();
    }

    /** Section 1, "reply gate": release from the head while the head may leave. */
    private void releaseGates() {
        for (int s = 0; s < gates.size(); s++) {
            ArrayDeque<Slot> gate = gates.get(s);
            while (!gate.isEmpty()) {
                Slot head = gate.peekFirst();
                String text;
                if (head.dependency() <= commit) {
                    text = head.text();
                } else if (failure != 0 && head.dependency() >= failure) {
                    text = head.seq() != 0
                            ? "-UNCERTAIN persistence failed at seq " + failure + "; the outcome of this write is unknown"
                            : "-UNCERTAIN persistence failed at seq " + failure + "; this reply depended on a write at or after it";
                } else {
                    break;
                }
                gate.removeFirst();
                sent.get(s).add(new Out(text, head.seq(), head.position()));
            }
        }
    }

    private void noteRead(int session, long dependency) {
        if (dependency > commit) {
            for (Write w : pending) {
                if (w.seq() == dependency && w.session() != session) {
                    sawHeldReadOnOtherSession = true;
                }
            }
        }
    }

    private void observe() {
        Map<String, Integer> writesPerKey = new HashMap<>();
        for (Write w : pending) {
            for (Map.Entry<String, String> e : w.effects().entrySet()) {
                if (e.getValue() == null) {
                    sawPendingDelete = true;
                }
                if (writesPerKey.merge(e.getKey(), 1, Integer::sum) >= 2) {
                    sawTwoPendingWritesToOneKey = true;
                }
            }
        }
    }
}
