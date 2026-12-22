package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;

/**
 * ADR-009, section 9: {@link OrderingProperties}' scripts with time. Random scripts over one to four
 * sessions and three keys mix SET (plain, NX, XX, with or without PX/EX; values that are integers,
 * near either end of 64 bits, or not integers), GET, MGET, DEL, EXISTS, EXPIRE, PEXPIRE, PERSIST,
 * TTL, PTTL, INCR, DECR, INCRBY (small, or by either extreme), MSET (a key may be named twice), LPUSH, RPUSH,
 * LPOP, RPOP (with and without a count), LRANGE, LLEN, HSET, HGET, HDEL, HGETALL, HLEN, DBSIZE (ADR-010; the
 * same keys, so types collide, and lists and hashes empty often) and PING with commit-stage steps,
 * clock steps (forward and back 0 to 5,000 ms) and expiry-slice steps, against {@link ExpiryModel}.
 *
 * <p>After every step: each session's replies (text, seq, position, time), L, C, F, the pending log,
 * the overlay (with expiries), the held replies and the executor's time equal the model's; committed
 * state equals the model's on the entries live at the executor's time (ADR-003 invariant 2, as
 * amended); and every committed entry the engine holds is the model's (E-1: a Put applied whatever
 * its expiry), while every entry it no longer holds was removable under the removal rule (E-2, E-5)
 * before or after the step.
 */
class ExpiryProperties {

    enum Op { SET, GET, DEL, EXISTS, EXPIRE, PEXPIRE, PERSIST, TTL, PTTL, PING, INCR, DECR, INCRBY, MGET, MSET,
        LPUSH, RPUSH, LPOP, RPOP, LRANGE, LLEN, HSET, HGET, HDEL, HGETALL, HLEN, DBSIZE }

    sealed interface Step permits Send, Release, ReleaseAll, Fail, Clock, Slices {
    }

    /**
     * {@code condition}: 0 none, 1 NX, 2 XX; for INCRBY: 0 by {@code time}, 1 by 2^63 - 1, 2 by -2^63.
     * For a pop: 0 no count, 1 a count of 0 to 3, 2 a count of 10; for HDEL: 2 names every field. {@code time}: SET's ms (0: none; negative: EX of -time seconds), EXPIRE's amount.
     */
    record Send(int session, Op op, List<String> keys, int condition, long time) implements Step {
    }

    record Release(int count) implements Step {
    }

    record ReleaseAll() implements Step {
    }

    record Fail() implements Step {
    }

    record Clock(long millis) implements Step {
    }

    record Slices(int count) implements Step {
    }

    record Script(int sessions, List<Step> steps) {
    }

    record Coverage(boolean expiredPendingRead, boolean expiredCommittedRead, boolean failure, boolean noOpWrite,
            boolean removed, boolean counterError, boolean counterKeepingAnExpiry, boolean msetRepeatedKey,
            boolean wrongType, boolean listEmptied, boolean popOfAPendingList, boolean hashEmptied, boolean readOfAPendingHash,
            boolean dbsizeOfPendingKeys) {
    }

    private static final Arbitrary<List<String>> KEYS = Arbitraries.of("a", "b", "c").list()
            .ofMinSize(1).ofMaxSize(3).withSizeDistribution(RandomDistribution.uniform());
    private static final Arbitrary<Long> SET_TIME = Arbitraries.frequencyOf(
            Tuple.of(40, Arbitraries.just(0L)),
            Tuple.of(45, Arbitraries.longs().between(1, 1_000)),
            Tuple.of(15, Arbitraries.longs().between(1, 3).map(s -> -s)));
    private static final Arbitrary<Long> EXPIRE_TIME = Arbitraries.frequencyOf(
            Tuple.of(10, Arbitraries.longs().between(-10, 0)),
            Tuple.of(90, Arbitraries.longs().between(1, 3_000)));

    /**
     * One script's mix of commands. Every mix has every command; each leans towards one type, because the
     * three types share three keys, and in one even mix they would replace each other before a list or a
     * hash grew, emptied or was read while pending.
     */
    private static Arbitrary<Script> scripts(int strings, int lists, int hashes) {
        Arbitrary<Op> op = Arbitraries.frequency(
                Tuple.of(6 * strings, Op.SET), Tuple.of(3 * strings, Op.GET), Tuple.of(2 * strings, Op.INCR),
                Tuple.of(strings, Op.DECR), Tuple.of(2 * strings, Op.INCRBY), Tuple.of(2 * strings, Op.MGET),
                Tuple.of(2 * strings, Op.MSET),
                Tuple.of(2 * lists, Op.LPUSH), Tuple.of(2 * lists, Op.RPUSH), Tuple.of(3 * lists, Op.LPOP),
                Tuple.of(3 * lists, Op.RPOP), Tuple.of(2 * lists, Op.LRANGE), Tuple.of(lists, Op.LLEN),
                Tuple.of(6 * hashes, Op.HSET), Tuple.of(2 * hashes, Op.HGET), Tuple.of(6 * hashes, Op.HDEL),
                Tuple.of(5 * hashes, Op.HGETALL), Tuple.of(hashes, Op.HLEN),
                Tuple.of(5, Op.DEL), Tuple.of(5, Op.EXISTS), Tuple.of(6, Op.EXPIRE), Tuple.of(12, Op.PEXPIRE),
                Tuple.of(5, Op.PERSIST), Tuple.of(5, Op.TTL), Tuple.of(5, Op.PTTL), Tuple.of(3, Op.PING),
                Tuple.of(5, Op.DBSIZE));
        Arbitrary<Step> send = Combinators.combine(
                Arbitraries.integers().between(0, 3), op, KEYS,
                Arbitraries.frequency(Tuple.of(60, 0), Tuple.of(20, 1), Tuple.of(20, 2)),
                Arbitraries.oneOf(SET_TIME, EXPIRE_TIME))
                .as((s, o, keys, condition, time) -> (Step) new Send(s, o, keys, condition, time));
        Arbitrary<Step> step = Arbitraries.frequencyOf(
                Tuple.of(62, send),
                Tuple.of(12, Arbitraries.integers().between(1, 3).map(n -> (Step) new Release(n))),
                Tuple.of(5, Arbitraries.just((Step) new ReleaseAll())),
                Tuple.of(2, Arbitraries.just((Step) new Fail())),
                Tuple.of(10, Arbitraries.longs().between(0, 5_000).map(ms -> (Step) new Clock(ms))),
                Tuple.of(4, Arbitraries.longs().between(-5_000, 0).map(ms -> (Step) new Clock(ms))),
                Tuple.of(5, Arbitraries.integers().between(1, 3).map(n -> (Step) new Slices(n))));
        return Combinators.combine(
                Arbitraries.integers().between(1, 4),
                step.list().ofMinSize(1).ofMaxSize(50).withSizeDistribution(RandomDistribution.uniform()))
                .as(Script::new).withoutEdgeCases();
    }

    private static final Arbitrary<Script> SCRIPT = Arbitraries.frequencyOf(
            Tuple.of(4, scripts(8, 1, 1)), Tuple.of(3, scripts(1, 8, 1)), Tuple.of(3, scripts(1, 1, 8)));

    @Provide
    Arbitrary<Script> scripts() {
        return SCRIPT;
    }

    @Property
    void modelAgrees(@ForAll("scripts") Script script) {
        Coverage c = TryTimeLimit.run(() -> run(script));
        Statistics.label("read of an expired pending entry").collect(c.expiredPendingRead() ? "yes" : "no");
        Statistics.label("read of an expired committed entry").collect(c.expiredCommittedRead() ? "yes" : "no");
        Statistics.label("failure").collect(c.failure() ? "yes" : "no");
        Statistics.label("write that changed nothing").collect(c.noOpWrite() ? "yes" : "no");
        Statistics.label("expired entry removed").collect(c.removed() ? "yes" : "no");
        Statistics.label("counter error").collect(c.counterError() ? "yes" : "no");
        Statistics.label("counter on a value with an expiry").collect(c.counterKeepingAnExpiry() ? "yes" : "no");
        Statistics.label("MSET with a repeated key").collect(c.msetRepeatedKey() ? "yes" : "no");
        Statistics.label("WRONGTYPE").collect(c.wrongType() ? "yes" : "no");
        Statistics.label("list emptied by a pop").collect(c.listEmptied() ? "yes" : "no");
        Statistics.label("pop of a pending list").collect(c.popOfAPendingList() ? "yes" : "no");
        Statistics.label("hash emptied by HDEL").collect(c.hashEmptied() ? "yes" : "no");
        Statistics.label("HGETALL of a pending hash").collect(c.readOfAPendingHash() ? "yes" : "no");
        Statistics.label("DBSIZE that counts pending keys").collect(c.dbsizeOfPendingKeys() ? "yes" : "no");
        Statistics.label("DBSIZE that counts pending keys").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("hash emptied by HDEL").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("HGETALL of a pending hash").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("WRONGTYPE").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("list emptied by a pop").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("pop of a pending list").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("read of an expired pending entry").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("read of an expired committed entry").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("failure").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("expired entry removed").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("counter error").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("counter on a value with an expiry").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
        Statistics.label("MSET with a repeated key").coverage(cov -> cov.check("yes").percentage(p -> p >= 5));
    }

    private static Coverage run(Script script) {
        ManualClock clock = ManualClock.frozenAt(Harness.START);
        ExpiryModel model = new ExpiryModel(script.sessions(), 0); // the executor's time before its first reading
        boolean removed = false;
        try (Harness h = new Harness(ControllableCommitStage.paused(), Harness.settings(clock))) {
            List<Client> clients = new ArrayList<>();
            for (int i = 0; i < script.sessions(); i++) {
                clients.add(h.client());
            }
            int index = 0;
            for (Step step : script.steps()) {
                index++;
                List<?> pendingBefore = model.pendingSnapshot();
                apply(step, index, script.sessions(), h, clock, clients, model);
                removed |= compare(h, clients, model, pendingBefore, "after step " + index + " " + step);
            }
            List<?> pendingBefore = model.pendingSnapshot();
            h.stage.releaseAll();
            model.release(model.last);
            removed |= compare(h, clients, model, pendingBefore, "after the final release");
            for (int i = 0; i < clients.size(); i++) {
                assertEquals(0, model.held(i), "the model still holds replies for session " + i);
            }
            assertEquals(List.of(), h.fatals, "the executor stopped");
        }
        return new Coverage(model.sawExpiredPendingRead, model.sawExpiredCommittedRead, model.sawFailure, model.sawNoOpWrite,
                removed, model.sawCounterError, model.sawCounterKeepingAnExpiry, model.sawMsetRepeatedKey, model.sawWrongType,
                model.sawListEmptied, model.sawPopOfAPendingList, model.sawHashEmptied, model.sawReadOfAPendingHash,
                model.sawDbsizeOfPendingKeys);
    }

    private static void apply(Step step, int index, int sessions, Harness h, ManualClock clock, List<Client> clients,
            ExpiryModel model) {
        long now = clock.peek();
        switch (step) {
            case Send s -> {
                int session = s.session() % sessions;
                Client client = clients.get(session);
                String key = s.keys().get(0);
                switch (s.op()) {
                    case SET -> {
                        String value = value(index);
                        Command.Condition condition = Command.Condition.values()[s.condition()];
                        long t = s.time() > 3_000 || s.time() < -3 ? 0 : s.time(); // EXPIRE_TIME values used as SET times
                        long ms = t < 0 ? -t * 1_000 : t;
                        Command.TimeUnit unit = t < 0 ? Command.TimeUnit.SECONDS : Command.TimeUnit.MILLISECONDS;
                        client.send(new Command.Set(Cmd.key(key), Cmd.bytes(value), condition, Math.abs(t), unit));
                        model.set(now, session, key, value, condition == Command.Condition.ALWAYS ? "" : condition.name(), ms);
                    }
                    case GET -> {
                        client.send(Cmd.get(key));
                        model.get(now, session, key);
                    }
                    case DEL -> {
                        client.send(Cmd.del(s.keys().toArray(String[]::new)));
                        model.del(now, session, s.keys());
                    }
                    case EXISTS -> {
                        client.send(Cmd.exists(s.keys().toArray(String[]::new)));
                        model.exists(now, session, s.keys());
                    }
                    case EXPIRE -> {
                        long seconds = Math.floorDiv(s.time(), 1_000); // -1 to 3 seconds
                        client.send(Cmd.expire(key, seconds));
                        model.expire(now, session, key, seconds * 1_000);
                    }
                    case PEXPIRE -> {
                        client.send(Cmd.pexpire(key, s.time()));
                        model.expire(now, session, key, s.time());
                    }
                    case PERSIST -> {
                        client.send(Cmd.persist(key));
                        model.persist(now, session, key);
                    }
                    case TTL -> {
                        client.send(Cmd.ttl(key));
                        model.ttl(now, session, key, false);
                    }
                    case PTTL -> {
                        client.send(Cmd.pttl(key));
                        model.ttl(now, session, key, true);
                    }
                    case PING -> {
                        client.send(Cmd.ping());
                        model.ping(now, session);
                    }
                    case DBSIZE -> {
                        client.send(Cmd.dbsize());
                        model.dbsize(now, session);
                    }
                    case INCR -> {
                        client.send(Cmd.incr(key));
                        model.incr(now, session, key, 1);
                    }
                    case DECR -> {
                        client.send(Cmd.decr(key));
                        model.incr(now, session, key, -1);
                    }
                    case INCRBY -> {
                        long by = s.condition() == 1 ? Long.MAX_VALUE : s.condition() == 2 ? Long.MIN_VALUE : s.time();
                        client.send(Cmd.incrby(key, by));
                        model.incr(now, session, key, by);
                    }
                    case MGET -> {
                        client.send(Cmd.mget(s.keys().toArray(String[]::new)));
                        model.mget(now, session, s.keys());
                    }
                    case MSET -> {
                        List<String> values = new ArrayList<>();
                        String[] kv = new String[s.keys().size() * 2];
                        for (int k = 0; k < s.keys().size(); k++) {
                            values.add(value(index) + "." + k); // a repeated key gets a different value each time
                            kv[2 * k] = s.keys().get(k);
                            kv[2 * k + 1] = values.get(k);
                        }
                        client.send(Cmd.mset(kv));
                        model.mset(now, session, s.keys(), values);
                    }
                    case LPUSH, RPUSH -> {
                        boolean left = s.op() == Op.LPUSH;
                        List<String> elements = new ArrayList<>();
                        for (int k = 0; k < s.keys().size(); k++) {
                            elements.add("e" + index + "." + k);
                        }
                        client.send(new Command.Push(Cmd.key(key), left, Cmd.elements(elements.toArray(String[]::new))));
                        model.push(now, session, key, left, elements);
                    }
                    case LPOP, RPOP -> {
                        boolean left = s.op() == Op.LPOP;
                        long count = s.condition() == 0 ? -1 : s.condition() == 1 ? Math.floorMod(s.time(), 4) : 10;
                        client.send(new Command.Pop(Cmd.key(key), left, count));
                        model.pop(now, session, key, left, count);
                    }
                    case LRANGE -> {
                        long start = s.condition() == 0 ? 0 : Math.floorMod(s.time(), 9) - 4;
                        long stop = s.condition() == 0 ? -1 : Math.floorMod(s.time() / 9, 9) - 4;
                        client.send(Cmd.lrange(key, start, stop));
                        model.lrange(now, session, key, start, stop);
                    }
                    case LLEN -> {
                        client.send(Cmd.llen(key));
                        model.llen(now, session, key);
                    }
                    // A hash's fields are named by the step's keys: three names, so fields repeat and collide.
                    case HSET -> {
                        List<String> values = new ArrayList<>();
                        String[] fv = new String[s.keys().size() * 2];
                        for (int k = 0; k < s.keys().size(); k++) {
                            values.add("h" + index + "." + k);
                            fv[2 * k] = s.keys().get(k);
                            fv[2 * k + 1] = values.get(k);
                        }
                        client.send(Cmd.hset(hashKey(s), fv));
                        model.hset(now, session, hashKey(s), s.keys(), values);
                    }
                    case HGET -> {
                        client.send(Cmd.hget(hashKey(s), key));
                        model.hget(now, session, hashKey(s), key);
                    }
                    case HDEL -> {
                        List<String> fields = s.condition() == 2 ? List.of("a", "b", "c", "a") : s.keys();
                        client.send(Cmd.hdel(hashKey(s), fields.toArray(String[]::new)));
                        model.hdel(now, session, hashKey(s), fields);
                    }
                    case HGETALL -> {
                        client.send(Cmd.hgetall(hashKey(s)));
                        model.hgetall(now, session, hashKey(s));
                    }
                    case HLEN -> {
                        client.send(Cmd.hlen(hashKey(s)));
                        model.hlen(now, session, hashKey(s));
                    }
                }
            }
            case Release r -> {
                long target = Math.min(model.commit + r.count(), model.last);
                h.stage.releaseThrough(target);
                model.release(target);
            }
            case ReleaseAll a -> {
                h.stage.releaseThrough(model.last);
                model.release(model.last);
            }
            case Fail f -> {
                h.stage.failNow();
                model.fail();
            }
            case Clock c -> {
                if (c.millis() >= 0) {
                    clock.advance(c.millis());
                } else {
                    clock.back(-c.millis());
                }
            }
            case Slices sl -> {
                h.slices(sl.count()); // reads the clock once, like an idle slice
                model.now = Math.max(model.now, now);
            }
        }
    }

    /** The key of a hash command, chosen apart from its fields. */
    private static String hashKey(Send s) {
        return List.of("a", "b", "c").get((int) Math.floorMod(s.time(), 3L));
    }

    /** SET's value for step {@code index}: not an integer, a small integer, or one near either end of 64 bits. */
    private static String value(int index) {
        return switch (index % 5) {
            case 0 -> "v" + index;
            case 1 -> Integer.toString(index);
            case 2 -> Integer.toString(-index);
            case 3 -> Long.toString(Long.MAX_VALUE - index % 3);
            default -> Long.toString(Long.MIN_VALUE + index % 3);
        };
    }

    /** Compares; returns whether the engine had removed an expired entry the model still held. */
    private static boolean compare(Harness h, List<Client> clients, ExpiryModel model, List<?> pendingBefore, String when) {
        h.sync(); // also checks the engine's invariants (2, 3, 7 and the volatile set)
        for (int i = 0; i < clients.size(); i++) {
            List<ExpiryModel.Out> want = model.sent.get(i);
            List<Reply> replies = clients.get(i).replies();
            List<ExpiryModel.Out> got = new ArrayList<>();
            for (int r = 0; r < replies.size(); r++) {
                got.add(out(replies.get(r), r < want.size() ? want.get(r).text() : ""));
            }
            assertEquals(want, got, "replies of session " + i + " " + when);
        }
        Client[] cs = clients.toArray(Client[]::new);
        Snapshot engine = h.view(v -> snapshot(v, cs));
        // Entries the engine removed: each must have been removable before or after the step.
        boolean removed = false;
        for (String key : List.copyOf(model.committed.keySet())) {
            if (!engine.allCommitted().containsKey(key)) {
                assertTrue(model.removable(key, pendingBefore) || model.removable(key, model.pendingSnapshot()),
                        "the engine removed the committed entry for " + key + " though the removal rule forbids it, " + when);
                model.forget(key);
                removed = true;
            }
        }
        Map<String, String> modelAll = new TreeMap<>();
        model.committed.forEach((k, e) -> modelAll.put(k, e.shown() + "@" + ExpiryModel.at(e.at())));
        assertEquals(modelAll, engine.allCommitted(), "committed entries (E-1: applied whatever their expiry) " + when);
        Snapshot expected = new Snapshot(model.last, model.commit, model.failure, model.now, model.pendingSeqs(),
                model.overlay(), model.visibleCommitted(), engine.allCommitted(), heldIn(model, cs.length));
        assertEquals(expected, engine, "state " + when);
        return removed;
    }

    private record Snapshot(long last, long commit, long failure, long now, List<Long> pending, Map<String, String> overlay,
                            Map<String, String> visibleCommitted, Map<String, String> allCommitted, List<Integer> held) {
    }

    private static Snapshot snapshot(StoreView v, Client[] clients) {
        Map<String, String> overlay = new TreeMap<>();
        v.overlay().forEach((k, e) -> overlay.put(k.toString(),
                e.seq() + "=" + (e.deleted() ? "null@-" : shown(e.value(), e.list(), e.hash()) + "@" + ExpiryModel.at(e.at()))));
        Map<String, String> visible = new TreeMap<>();
        Map<String, String> all = new TreeMap<>();
        v.committedEntries().forEach((k, e) -> {
            String text = shown(e.value(), e.list(), e.hash()) + "@" + ExpiryModel.at(e.at());
            all.put(k.toString(), text);
            if (Expiry.live(e.at(), v.now())) {
                visible.put(k.toString(), text);
            }
        });
        List<Integer> held = new ArrayList<>();
        for (Client c : clients) {
            held.add(v.heldReplies(c.session));
        }
        return new Snapshot(v.lastAssigned(), v.commitPoint(), v.failurePoint(), v.now(), v.pendingSeqs(), overlay, visible,
                all, held);
    }

    private static String shown(byte[] value, StoreView.ListEntry list, StoreView.HashEntry hash) {
        if (hash != null) {
            Map<String, String> fields = new TreeMap<>();
            hash.fields().forEach((f, v) -> fields.put(f.toString(), Cmd.text(v)));
            return fields.toString();
        }
        return list == null ? Cmd.text(value) : list.elements().stream().map(Cmd::text).toList().toString();
    }

    private static List<Integer> heldIn(ExpiryModel model, int sessions) {
        List<Integer> held = new ArrayList<>();
        for (int i = 0; i < sessions; i++) {
            held.add(model.held(i));
        }
        return held;
    }

    /**
     * The reply as the model writes it, given what the model expects: "*{" for {@code HGETALL}'s pairs, whose
     * order is not defined; "#least..most" for {@code DBSIZE}, which becomes that text if it lies in the range.
     */
    private static ExpiryModel.Out out(Reply r, String expected) {
        if (expected.startsWith("#") && r.result() instanceof Result.Int(long n)) {
            String[] ends = expected.substring(1).split("\\.\\.");
            boolean within = Long.parseLong(ends[0]) <= n && n <= Long.parseLong(ends[1]);
            return new ExpiryModel.Out(within ? expected : ":" + n, r.seq(), r.position(), r.time());
        }
        if (expected.startsWith("*{") && r.result() instanceof Result.Array) {
            return new ExpiryModel.Out("*" + Cmd.pairs(r.result()), r.seq(), r.position(), r.time());
        }
        String text = switch (r.result()) {
            case Result.Status s -> "+" + s.text();
            case Result.Bulk b -> "$" + new String(b.value(), StandardCharsets.UTF_8);
            case Result.Nil n -> "$nil";
            case Result.NilArray n -> "*nil";
            case Result.Int i -> ":" + i.value();
            case Result.Err e -> "-" + e.text();
            case Result.Array a -> java.util.Arrays.stream(a.values())
                    .map(v -> v == null ? "$nil" : "$" + new String(v, StandardCharsets.UTF_8))
                    .collect(java.util.stream.Collectors.joining(",", "*[", "]"));
        };
        return new ExpiryModel.Out(text, r.seq(), r.position(), r.time());
    }
}
