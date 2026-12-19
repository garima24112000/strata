package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.text;
import static io.github.garima24112000.strata.engine.Cmd.readOnly;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * ADR-003, section 10, step by step. Start: committed k = v1, C = L = 10. Client A sends SET k v2
 * and GET k; client B sends GET k, which reaches the executor after A's two. Each step checks L, C,
 * F, the overlay, the replies held per client and what has been sent. Steps 1 and 2 of the ADR (the
 * readers parsing and taking credit) belong to the server; here a command reaches the executor
 * when it is submitted.
 */
class WorkedTimelinesTest {

    @Test
    void commitSucceeds() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            Client b = h.client();
            start(h);

            a.send(set("k", "v2"));          // step 3
            h.sync();
            expect(h, 11, 10, 0, Map.of("k", 11L), a, 1, b, 0);

            a.send(get("k"));                // step 4
            h.sync();
            expect(h, 11, 10, 0, Map.of("k", 11L), a, 2, b, 0);

            b.send(get("k"));                // step 5
            h.sync();
            expect(h, 11, 10, 0, Map.of("k", 11L), a, 2, b, 1);
            assertEquals(List.of(), a.replies());
            assertEquals(List.of(), b.replies());

            h.stage.releaseThrough(11);      // steps 6 and 7
            h.sync();
            expect(h, 11, 11, 0, Map.of(), a, 0, b, 0);
            assertEquals("v2", text(h.view(v -> v.committed().get(key("k")))));

            // step 8: what each client received, in order
            assertEquals(List.of(Result.OK, bulk("v2")), a.results());
            assertEquals(List.of(bulk("v2")), b.results());
        }
    }

    @Test
    void commitFails() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            Client b = h.client();
            start(h);
            a.send(set("k", "v2"), get("k"));  // steps 3 and 4
            b.send(get("k"));                  // step 5
            h.sync();
            expect(h, 11, 10, 0, Map.of("k", 11L), a, 2, b, 1);

            h.stage.failNow();                 // steps 6 and 7: failed from 11
            h.sync();
            expect(h, 11, 10, 11, Map.of(), a, 0, b, 0);
            assertEquals("v1", text(h.view(v -> v.committed().get(key("k")))));

            // step 8
            assertEquals(List.of(uncertainWrite(11), uncertainDependent(11)), a.results());
            assertEquals(List.of(uncertainDependent(11)), b.results());

            b.send(get("k"));                  // step 9
            h.sync();
            assertEquals(List.of(uncertainDependent(11), bulk("v1")), b.results());

            a.send(set("k", "v3"));            // step 10
            h.sync();
            assertEquals(readOnly(11), a.results().get(2));
            assertEquals(0, a.replies().get(2).seq());
            expect(h, 11, 10, 11, Map.of(), a, 0, b, 0);
        }
    }

    /** Commits ten writes so that k = v1 and C = L = 10. */
    private static void start(Harness h) {
        h.commitInitial("k", "v1", 10);
        expectPoints(h, 10, 10, 0);
    }

    private static void expect(Harness h, long l, long c, long f, Map<String, Long> overlay,
                               Client a, int heldA, Client b, int heldB) {
        expectPoints(h, l, c, f);
        Map<String, Long> actual = h.view(v -> {
            Map<String, Long> m = new TreeMap<>();
            v.overlay().forEach((k, e) -> m.put(k.toString(), e.seq()));
            return m;
        });
        assertEquals(new TreeMap<>(overlay), actual, "overlay");
        assertEquals(heldA, h.held(a), "replies held for A");
        assertEquals(heldB, h.held(b), "replies held for B");
    }

    private static void expectPoints(Harness h, long l, long c, long f) {
        assertEquals(List.of(l, c, f), h.view(v -> List.of(v.lastAssigned(), v.commitPoint(), v.failurePoint())), "L, C, F");
    }
}
