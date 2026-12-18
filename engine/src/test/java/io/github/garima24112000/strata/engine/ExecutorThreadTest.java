package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.ping;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-003, invariant 12 (ADR-002, section 1): the executor never blocks. */
class ExecutorThreadTest {

    @Test
    void executorKeepsServingOthersWhileCommitsStallAndASessionIsNeverDrained() throws Exception {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            // A session whose replies are never taken: its sink does nothing.
            Session stuck = h.executor.openSession(() -> { });
            for (int i = 0; i < 10_000; i++) {
                h.executor.submit(stuck, set("s" + (i % 100), "x" + i));
            }
            Client other = h.client();
            other.send(ping(), get("k"));
            other.awaitReplies(2, Harness.LIMIT);
            assertEquals(List.of(Result.PONG, bulk("v1")), other.results());
            assertEquals(10_000, h.view(v -> v.heldReplies(stuck)).intValue(), "the stuck session's writes are all held");

            // A control event (commit) is processed, releasing 10,000 replies nobody takes.
            h.stage.releaseAll();
            assertEquals(10_001, h.commitPoint());
            other.send(ping());
            other.awaitReplies(3, Harness.LIMIT);
            int queued = 0;
            while (stuck.pollReleased() != null) {
                queued++;
            }
            assertEquals(10_000, queued, "released replies wait in the outbound queue without blocking the executor");
        }
    }
}
