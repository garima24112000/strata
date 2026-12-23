package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
 * ADR-003, section 9: random scripts against {@link OrderingModel}. Each script has one to four
 * sessions and three keys, and mixes SET, GET, DEL, EXISTS and PING with commit-stage steps
 * (release a few, release all, fail at most once). After every step the replies each session has
 * received, L, C, F, the pending log, the overlay, committed state and the replies held must equal
 * the model's, and the engine's own invariant check must pass. At the end everything is released
 * and no reply may still be held (invariant 11).
 */
class OrderingProperties {

    enum Op { SET, GET, DEL, EXISTS, PING }

    sealed interface Step permits Send, Release, ReleaseAll, Fail {
    }

    record Send(int session, Op op, List<String> keys) implements Step {
    }

    record Release(int count) implements Step {
    }

    record ReleaseAll() implements Step {
    }

    record Fail() implements Step {
    }

    record Script(int sessions, List<Step> steps) {
    }

    record Coverage(boolean failure, boolean pendingDelete, boolean twoPendingWrites, boolean heldReadOnOtherSession) {
    }

    // Built once: building arbitraries per try is slow in jqwik (journal, step 1.3).
    private static final Arbitrary<List<String>> KEYS = Arbitraries.of("a", "b", "c").list()
            .ofMinSize(1).ofMaxSize(3).withSizeDistribution(RandomDistribution.uniform());
    private static final Arbitrary<Step> SEND = Combinators.combine(
            Arbitraries.integers().between(0, 3),
            Arbitraries.frequency(Tuple.of(35, Op.SET), Tuple.of(25, Op.GET), Tuple.of(15, Op.DEL),
                    Tuple.of(15, Op.EXISTS), Tuple.of(10, Op.PING)),
            KEYS).as((s, op, keys) -> (Step) new Send(s, op, keys));
    private static final Arbitrary<Step> STEP = Arbitraries.frequencyOf(
            Tuple.of(75, SEND),
            Tuple.of(14, Arbitraries.integers().between(1, 3).map(n -> (Step) new Release(n))),
            Tuple.of(6, Arbitraries.just((Step) new ReleaseAll())),
            Tuple.of(3, Arbitraries.just((Step) new Fail())));
    private static final Arbitrary<Script> SCRIPT = Combinators.combine(
            Arbitraries.integers().between(1, 4),
            STEP.list().ofMinSize(1).ofMaxSize(40).withSizeDistribution(RandomDistribution.uniform()))
            .as(Script::new).withoutEdgeCases();

    @Provide
    Arbitrary<Script> scripts() {
        return SCRIPT;
    }

    @Property
    void modelAgrees(@ForAll("scripts") Script script) {
        Coverage c = TryTimeLimit.run(() -> run(script));
        Statistics.label("failure").collect(c.failure() ? "yes" : "no");
        Statistics.label("pending delete").collect(c.pendingDelete() ? "yes" : "no");
        Statistics.label("two pending writes to one key").collect(c.twoPendingWrites() ? "yes" : "no");
        Statistics.label("held read on another session").collect(c.heldReadOnOtherSession() ? "yes" : "no");
        Statistics.label("failure").coverage(cov -> cov.check("yes").percentage(p -> p >= 10));
        Statistics.label("pending delete").coverage(cov -> cov.check("yes").percentage(p -> p >= 10));
        Statistics.label("two pending writes to one key").coverage(cov -> cov.check("yes").percentage(p -> p >= 10));
        Statistics.label("held read on another session").coverage(cov -> cov.check("yes").percentage(p -> p >= 10));
    }

    private static Coverage run(Script script) {
        OrderingModel model = new OrderingModel(script.sessions());
        try (Harness h = new Harness()) {
            List<Client> clients = new ArrayList<>();
            for (int i = 0; i < script.sessions(); i++) {
                clients.add(h.client());
            }
            int index = 0;
            for (Step step : script.steps()) {
                index++;
                apply(step, index, script.sessions(), h, clients, model);
                compare(h, clients, model, "after step " + index + " " + step);
            }
            h.stage.releaseAll();
            model.release(model.last);
            compare(h, clients, model, "after the final release");
            for (int i = 0; i < clients.size(); i++) {
                assertEquals(0, model.held(i), "the model still holds replies for session " + i);
            }
            assertEquals(List.of(), h.fatals, "the executor stopped");
        }
        return new Coverage(model.sawFailure, model.sawPendingDelete, model.sawTwoPendingWritesToOneKey,
                model.sawHeldReadOnOtherSession);
    }

    private static void apply(Step step, int index, int sessions, Harness h, List<Client> clients, OrderingModel model) {
        switch (step) {
            case Send s -> {
                int session = s.session() % sessions;
                Client client = clients.get(session);
                String key = s.keys().get(0);
                switch (s.op()) {
                    case SET -> {
                        String value = "v" + index;
                        client.send(Cmd.set(key, value));
                        model.set(session, key, value);
                    }
                    case GET -> {
                        client.send(Cmd.get(key));
                        model.get(session, key);
                    }
                    case DEL -> {
                        client.send(Cmd.del(s.keys().toArray(String[]::new)));
                        model.del(session, s.keys());
                    }
                    case EXISTS -> {
                        client.send(Cmd.exists(s.keys().toArray(String[]::new)));
                        model.exists(session, s.keys());
                    }
                    case PING -> {
                        client.send(Cmd.ping());
                        model.ping(session);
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
        }
    }

    private static void compare(Harness h, List<Client> clients, OrderingModel model, String when) {
        h.sync(); // also checks the engine's invariants (2, 3, 7)
        for (int i = 0; i < clients.size(); i++) {
            List<OrderingModel.Out> got = clients.get(i).replies().stream().map(OrderingProperties::out).toList();
            assertEquals(model.sent.get(i), got, "replies of session " + i + " " + when);
        }
        Client[] cs = clients.toArray(Client[]::new);
        Snapshot engine = h.view(v -> snapshot(v, cs));
        Snapshot expected = new Snapshot(model.last, model.commit, model.failure, model.pendingSeqs(), model.overlay(),
                new TreeMap<>(model.committed), heldIn(model, cs.length));
        assertEquals(expected, engine, "state " + when);
    }

    private record Snapshot(long last, long commit, long failure, List<Long> pending, Map<String, String> overlay,
                            Map<String, String> committed, List<Integer> held) {
    }

    private static Snapshot snapshot(StoreView v, Client[] clients) {
        Map<String, String> overlay = new TreeMap<>();
        v.overlay().forEach((k, e) -> overlay.put(k.toString(), e.seq() + "=" + Cmd.text(e.value())));
        Map<String, String> committed = new TreeMap<>();
        v.committed().forEach((k, value) -> committed.put(k.toString(), Cmd.text(value)));
        List<Integer> held = new ArrayList<>();
        for (Client c : clients) {
            held.add(v.heldReplies(c.session));
        }
        return new Snapshot(v.lastAssigned(), v.commitPoint(), v.failurePoint(), v.pendingSeqs(), overlay, committed, held);
    }

    private static List<Integer> heldIn(OrderingModel model, int sessions) {
        List<Integer> held = new ArrayList<>();
        for (int i = 0; i < sessions; i++) {
            held.add(model.held(i));
        }
        return held;
    }

    private static OrderingModel.Out out(Reply r) {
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
        return new OrderingModel.Out(text, r.seq(), r.position());
    }
}
