package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-010, section 9: the executor continues from the store, the seq and the time it is given. */
class StartStateTest {

    /** A store holding what seqs 1 to 41 left, whose last record was executed 5 s after {@link Harness#START}. */
    private static StartState recovered() {
        CommittedState store = new CommittedState();
        store.apply(CommittedStoreContract.record(40, CommittedStoreContract.put("k", "v1", Expiry.NONE)));
        store.apply(CommittedStoreContract.record(41, CommittedStoreContract.put("t", "x", Harness.START + 6_000)));
        return new StartState(store, 41, Harness.START + 5_000);
    }

    private static Harness start(ControllableCommitStage stage, StartState state) {
        return new Harness(stage, Harness.settings(ManualClock.frozenAt(Harness.START)), state);
    }

    @Test
    void theFirstSeqAndTheClockFloorContinueFromIt() {
        try (Harness h = start(ControllableCommitStage.pausedAfter(41), recovered())) {
            Client c = h.client();
            c.send(get("k"), pttl("t"), set("k", "v2"));
            h.sync();
            assertEquals(List.of(bulk("v1"), integer(1_000)), c.results(),
                    "recovered values are committed; the clock is behind the last record's time, so time stands at it");
            assertEquals(41, c.replies().get(0).position());
            assertEquals(42, h.lastAssigned());
            assertEquals(41, h.commitPoint());
            CommitRecord first = h.submitted().get(0);
            assertEquals(42, first.seq());
            assertEquals(Harness.START + 5_000, first.time(), "record times never decrease across a restart (E-4)");
            h.stage.releaseAll();
            h.sync();
            assertEquals(42, h.commitPoint());
        }
    }

    @Test
    void aFailureOfTheFirstNewWriteKeepsWhatWasRecovered() {
        try (Harness h = start(ControllableCommitStage.pausedAfter(41), recovered())) {
            Client c = h.client();
            c.send(set("k", "v2"));
            h.sync();
            h.stage.failNow();
            c.send(get("k"));
            h.sync();
            assertEquals(42, h.failurePoint());
            assertEquals(List.of(Cmd.uncertainWrite(42), bulk("v1")), c.results());
            assertEquals(List.of(), h.fatals);
        }
    }

    @Test
    void negativeSeqsAndTimesAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new StartState(new CommittedState(), -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new StartState(new CommittedState(), 0, -1));
    }
}
