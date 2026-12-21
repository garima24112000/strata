package io.github.garima24112000.strata.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A plain sequential model of ADR-003 with ADR-009's time and expiry, written from the ADRs' text,
 * not from the engine. Keys and values are strings; an entry is a value with an expiry ({@code at},
 * or {@link #NONE}); results are the text a client would see. The model keeps its own floored time:
 * each command reads the clock once.
 *
 * <p>A pending write is held as the entries it leaves (an {@code EXPIRE} leaves the value it found
 * with the new expiry), which is what committing it must produce (E-1). Expired committed entries are
 * kept: the engine may remove one only under the removal rule (section 3a), and the property checks
 * that, then calls {@link #forget} for each entry the engine removed.
 */
final class ExpiryModel {
    static final long NONE = Long.MIN_VALUE;

    record Out(String text, long seq, long position, long time) {
    }

    record Entry(String value, long at) {
        boolean liveAt(long t) {
            return at == NONE || t <= at;
        }
    }

    /** A pending write: key to the entry it leaves (null: deleted). */
    private record Write(long seq, long time, int session, Map<String, Entry> effects) {
    }

    private record Slot(String text, long dependency, long seq, long position, long time) {
    }

    /** What a command saw for a key: the entry if live (else null), and its dependency. */
    private record Seen(Entry live, long seq) {
    }

    final Map<String, Entry> committed = new TreeMap<>();
    private final List<Write> pending = new ArrayList<>();
    long last;
    long commit;
    long failure;
    long now;
    private final List<ArrayDeque<Slot>> gates = new ArrayList<>();
    final List<List<Out>> sent = new ArrayList<>();

    // Coverage.
    boolean sawExpiredPendingRead;
    boolean sawExpiredCommittedRead;
    boolean sawFailure;
    boolean sawNoOpWrite;
    boolean sawCounterError;
    boolean sawCounterKeepingAnExpiry;
    boolean sawMsetRepeatedKey;

    ExpiryModel(int sessions, long start) {
        this.now = start;
        for (int i = 0; i < sessions; i++) {
            gates.add(new ArrayDeque<>());
            sent.add(new ArrayList<>());
        }
    }

    /** One clock reading, at the start of every command (ADR-009, section 1). */
    private void read(long clock) {
        now = Math.max(now, clock);
    }

    private static String readOnly(long f) {
        return "-READONLY persistence failed at seq " + f + "; no writes are accepted until restart";
    }

    // ---- commands

    /** SET with a condition ("", "NX", "XX") and a relative time in ms (0: none). */
    void set(long clock, int session, String key, String value, String condition, long ms) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        if (!condition.isEmpty()) {
            Seen seen = see(key);
            boolean present = seen.live() != null;
            if (present == condition.equals("NX")) {
                sawNoOpWrite = true;
                add(session, new Slot("$nil", seen.seq(), 0, last, now));
                return;
            }
        }
        long seq = write(session, Map.of(key, new Entry(value, ms == 0 ? NONE : now + ms)));
        add(session, new Slot("+OK", seq, seq, seq, now));
    }

    void get(long clock, int session, String key) {
        read(clock);
        Seen seen = see(key);
        add(session, new Slot(seen.live() == null ? "$nil" : "$" + seen.live().value(), seen.seq(), 0, last, now));
    }

    void exists(long clock, int session, List<String> keys) {
        read(clock);
        long count = 0;
        long dependency = 0;
        for (String key : keys) {
            Seen seen = see(key);
            count += seen.live() == null ? 0 : 1;
            dependency = Math.max(dependency, seen.seq());
        }
        add(session, new Slot(":" + count, dependency, 0, last, now));
    }

    void del(long clock, int session, List<String> keys) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        long dependency = 0;
        Map<String, Entry> effects = new LinkedHashMap<>();
        for (String key : new LinkedHashSet<>(keys)) {
            Seen seen = see(key);
            dependency = Math.max(dependency, seen.seq());
            if (seen.live() != null) {
                effects.put(key, null);
            }
        }
        if (effects.isEmpty()) {
            sawNoOpWrite = true;
            add(session, new Slot(":0", dependency, 0, last, now));
            return;
        }
        long seq = write(session, effects);
        add(session, new Slot(":" + effects.size(), seq, seq, seq, now));
    }

    /** EXPIRE (ms = seconds * 1000) or PEXPIRE; small times only, so no range errors. */
    void expire(long clock, int session, String key, long ms) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        Seen seen = see(key);
        if (seen.live() == null) {
            sawNoOpWrite = true;
            add(session, new Slot(":0", seen.seq(), 0, last, now));
            return;
        }
        long at = now + ms;
        Map<String, Entry> effects = new LinkedHashMap<>();
        effects.put(key, at <= now ? null : new Entry(seen.live().value(), at));
        long seq = write(session, effects);
        add(session, new Slot(":1", seq, seq, seq, now));
    }

    void persist(long clock, int session, String key) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        Seen seen = see(key);
        if (seen.live() == null || seen.live().at() == NONE) {
            sawNoOpWrite = true;
            add(session, new Slot(":0", seen.seq(), 0, last, now));
            return;
        }
        long seq = write(session, Map.of(key, new Entry(seen.live().value(), NONE)));
        add(session, new Slot(":1", seq, seq, seq, now));
    }

    void ttl(long clock, int session, String key, boolean millis) {
        read(clock);
        Seen seen = see(key);
        long reply;
        if (seen.live() == null) {
            reply = -2;
        } else if (seen.live().at() == NONE) {
            reply = -1;
        } else {
            long ms = seen.live().at() - now;
            reply = millis ? ms : (ms + 500) / 1000;
        }
        add(session, new Slot(":" + reply, seen.seq(), 0, last, now));
    }

    /**
     * INCR (by 1), DECR (by -1), INCRBY (ADR-009, section 6): a live value must be Redis's strict
     * integer (written here from section 5's rule: optional minus, digits without a leading zero, not
     * -0, within 64 bits); overflow is an error; both errors change nothing and depend on what they
     * read; the result keeps the value's expiry.
     */
    void incr(long clock, int session, String key, long by) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        Seen seen = see(key);
        long current = 0;
        if (seen.live() != null) {
            Long parsed = strictInteger(seen.live().value());
            if (parsed == null) {
                sawCounterError = true;
                add(session, new Slot("-ERR value is not an integer or out of range", seen.seq(), 0, last, now));
                return;
            }
            current = parsed;
        }
        java.math.BigInteger sum = java.math.BigInteger.valueOf(current).add(java.math.BigInteger.valueOf(by));
        if (sum.bitLength() > 63) {
            sawCounterError = true;
            add(session, new Slot("-ERR increment or decrement would overflow", seen.seq(), 0, last, now));
            return;
        }
        long at = seen.live() == null ? NONE : seen.live().at();
        sawCounterKeepingAnExpiry |= at != NONE;
        long seq = write(session, Map.of(key, new Entry(sum.toString(), at)));
        add(session, new Slot(":" + sum, seq, seq, seq, now));
    }

    private static Long strictInteger(String text) {
        if (!text.matches("-?[1-9][0-9]*|0")) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException outOfRange) {
            return null;
        }
    }

    /**
     * MSET (ADR-009, section 7): one write of every pair, one seq, no expiry; a key named twice
     * takes its last value, in the order of its last occurrence. It always gets a seq.
     */
    void mset(long clock, int session, List<String> keys, List<String> values) {
        read(clock);
        if (failure != 0) {
            add(session, new Slot(readOnly(failure), 0, 0, last, now));
            return;
        }
        Map<String, Entry> effects = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            sawMsetRepeatedKey |= effects.remove(keys.get(i)) != null;
            effects.put(keys.get(i), new Entry(values.get(i), NONE));
        }
        long seq = write(session, effects);
        add(session, new Slot("+OK", seq, seq, seq, now));
    }

    /** MGET: every key at one time; a key named twice appears twice; the highest dependency. */
    void mget(long clock, int session, List<String> keys) {
        read(clock);
        StringBuilder text = new StringBuilder("*[");
        long dependency = 0;
        for (int i = 0; i < keys.size(); i++) {
            Seen seen = see(keys.get(i));
            text.append(i == 0 ? "" : ",").append(seen.live() == null ? "$nil" : "$" + seen.live().value());
            dependency = Math.max(dependency, seen.seq());
        }
        add(session, new Slot(text.append("]").toString(), dependency, 0, last, now));
    }

    void ping(long clock, int session) {
        read(clock);
        add(session, new Slot("+PONG", 0, 0, last, now));
    }

    // ---- the commit stage

    void release(long target) {
        if (failure != 0) {
            return;
        }
        long t = Math.min(target, last);
        while (!pending.isEmpty() && pending.get(0).seq() <= t) {
            Write w = pending.remove(0);
            w.effects().forEach((k, e) -> {
                if (e == null) {
                    committed.remove(k);
                } else {
                    committed.put(k, e); // applied even if already expired (E-1)
                }
            });
        }
        commit = Math.max(commit, t);
        releaseGates();
    }

    void fail() {
        if (failure != 0) {
            return;
        }
        failure = commit + 1;
        pending.clear();
        sawFailure = true;
        releaseGates();
    }

    // ---- the removal rule (ADR-009, section 3a, on the leader)

    /** The pending log as it is now, for {@link #removable(String, List)}. */
    List<?> pendingSnapshot() {
        return List.copyOf(pending);
    }

    /**
     * Whether the engine may remove the committed entry for {@code key} at the model's time, with the
     * pending log {@code snapshot}: expired, no overlay entry (E-2), and every pending record executed
     * after its expiry (E-5).
     */
    boolean removable(String key, List<?> snapshot) {
        Entry e = committed.get(key);
        if (e == null || e.liveAt(now)) {
            return false;
        }
        for (Object o : snapshot) {
            if (((Write) o).effects().containsKey(key)) {
                return false;
            }
        }
        return snapshot.isEmpty() || ((Write) snapshot.get(0)).time() > e.at();
    }

    /** The engine removed this expired entry (checked against {@link #removable} by the caller). */
    void forget(String key) {
        committed.remove(key);
    }

    // ---- views

    List<Long> pendingSeqs() {
        return pending.stream().map(Write::seq).toList();
    }

    /** Each key's latest pending entry: key to "seq=value@at" ("null" for a delete, "-" for no expiry). */
    Map<String, String> overlay() {
        Map<String, String> latest = new TreeMap<>();
        for (Write w : pending) {
            w.effects().forEach((k, e) -> latest.put(k, w.seq() + "=" + (e == null ? "null@-" : e.value() + "@" + at(e.at()))));
        }
        return latest;
    }

    /** Committed entries live at the model's time: key to "value@at". */
    Map<String, String> visibleCommitted() {
        Map<String, String> visible = new TreeMap<>();
        committed.forEach((k, e) -> {
            if (e.liveAt(now)) {
                visible.put(k, e.value() + "@" + at(e.at()));
            }
        });
        return visible;
    }

    static String at(long at) {
        return at == NONE ? "-" : Long.toString(at);
    }

    int held(int session) {
        return gates.get(session).size();
    }

    // ---- internals

    private long write(int session, Map<String, Entry> effects) {
        long seq = ++last;
        pending.add(new Write(seq, now, session, effects));
        return seq;
    }

    /** The latest pending write that touches the key, else committed state; judged at the model's time. */
    private Seen see(String key) {
        for (int i = pending.size() - 1; i >= 0; i--) {
            Write w = pending.get(i);
            if (w.effects().containsKey(key)) {
                Entry e = w.effects().get(key);
                if (e != null && !e.liveAt(now)) {
                    sawExpiredPendingRead = true;
                }
                return new Seen(e != null && e.liveAt(now) ? e : null, w.seq()); // expired or not, a dependency
            }
        }
        Entry e = committed.get(key);
        if (e != null && !e.liveAt(now)) {
            sawExpiredCommittedRead = true;
        }
        return new Seen(e != null && e.liveAt(now) ? e : null, 0);
    }

    private void add(int session, Slot slot) {
        gates.get(session).addLast(slot);
        releaseGates();
    }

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
                sent.get(s).add(new Out(text, head.seq(), head.position(), head.time()));
            }
        }
    }
}
