package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.persist;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 2: expiry and commit gating. Start of every timeline: committed {@code k = v1}
 * with no expiry, C = L = 10, the stage paused. Seq 11 is {@code SET k v2 PX 10} at START, so it
 * expires at START + 10; the other commands run at START + 20, when it has expired but is pending.
 */
class ExpiryVisibilityTest {

    private static Harness start() {
        Harness h = new Harness();
        h.commitInitial("k", "v1", 10);
        Client a = h.client();
        a.send(setPx("k", "v2", 10)); // seq 11
        h.sync();
        h.clock.advance(20);
        return h;
    }

    /** Section 2 (a). */
    @Test
    void readOfAnExpiredPendingValueDependsOnItsWrite() {
        try (Harness h = start()) {
            Client b = h.client();
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(), b.results(), "the nil waits for the write it depends on");
            h.stage.releaseThrough(11);
            h.sync();
            assertEquals(List.of(Result.NIL), b.results());
        }
        try (Harness h = start()) {
            Client b = h.client();
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(), b.results());
            h.stage.failNow();
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(uncertainDependent(11), bulk("v1")), b.results(),
                    "after the failure, v1 was the truth all along: the nil may not have been sent");
        }
    }

    /** Section 2 (b): every row, with commit and with failure. */
    @Test
    void existsTtlAndNoOpsOnAnExpiredPendingValueDependOnIt() {
        List<Command> commands = List.of(exists("k"), ttl("k"), pttl("k"), del("k"), expire("k", 100), persist("k"));
        try (Harness h = start()) {
            Client b = h.client();
            commands.forEach(b::send);
            h.sync();
            assertEquals(List.of(), b.results(), "every reply depends on seq 11");
            assertEquals(11, h.lastAssigned(), "none of them got a seq");
            h.stage.releaseThrough(11);
            h.sync();
            assertEquals(List.of(integer(0), integer(-2), integer(-2), integer(0), integer(0), integer(0)), b.results());
        }
        try (Harness h = start()) {
            Client b = h.client();
            commands.forEach(b::send);
            h.sync();
            h.stage.failNow();
            h.sync();
            assertEquals(java.util.Collections.nCopies(commands.size(), uncertainDependent(11)), b.results());
        }
    }

    /** Section 2 (b): SET NX on an expired pending entry sets (planted E17 treats it as present). */
    @Test
    void setNxOnAnExpiredPendingValueSets() {
        try (Harness h = start()) {
            Client b = h.client();
            b.send(set("k", "v3", Command.Condition.NX, 0), get("k"));
            h.sync();
            assertEquals(12, h.lastAssigned(), "the SET NX got seq 12");
            h.stage.releaseThrough(12);
            h.sync();
            assertEquals(List.of(Result.OK, bulk("v3")), b.results());
        }
        try (Harness h = start()) {
            Client b = h.client();
            b.send(set("k", "v3", Command.Condition.NX, 0));
            h.sync();
            h.stage.failNow(); // fails from 11: 12 cannot commit without it
            h.sync();
            assertEquals(List.of(uncertainWrite(11)), b.results());
        }
    }

    /** Section 2 (c): commands that change nothing are reads of what they consulted. */
    @Test
    void noOpWritesAreReadsOfWhatTheyConsulted() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 10);
            Client a = h.client();
            a.send(set("k", "v2"), del("gone")); // seq 11: k pending, live, no expiry
            h.sync();
            Client b = h.client();
            b.send(set("k", "x", Command.Condition.NX, 0), // live: nil, depends on 11
                    persist("k"), // live, no expiry: 0, depends on 11
                    set("other", "x", Command.Condition.XX, 0), // absent, committed: nil, no dependency
                    expire("other", 10)); // absent: 0, no dependency
            h.sync();
            assertEquals(11, h.lastAssigned(), "no seq for any of them");
            assertEquals(List.of(), b.results(), "the first two wait for seq 11, and the rest behind them");
            h.stage.releaseThrough(11);
            h.sync();
            assertEquals(List.of(Result.NIL, integer(0), Result.NIL, integer(0)), b.results());

            Client c = h.client();
            c.send(set("solo", "x", Command.Condition.XX, 0), expire("solo", 10), persist("solo"));
            h.sync();
            assertEquals(List.of(Result.NIL, integer(0), integer(0)), c.results(), "nothing pending consulted: at once");
        }
    }

    /** Section 2 (d): a result is fixed at execution and released unchanged after the expiry. */
    @Test
    void aReplyComputedBeforeExpiryIsReleasedUnchanged() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 10);
            Client a = h.client();
            a.send(setPx("k", "v2", 5)); // seq 11, at = START + 5
            Client b = h.client();
            b.send(get("k"), pttl("k")); // at START: v2 and 5, depending on 11
            h.sync();
            h.clock.advance(1_000); // the value has long expired when the commit arrives
            b.send(Cmd.ping());
            h.sync();
            h.stage.releaseThrough(11);
            h.sync();
            assertEquals(List.of(bulk("v2"), integer(5), Result.PONG), b.results());
        }
    }
}
