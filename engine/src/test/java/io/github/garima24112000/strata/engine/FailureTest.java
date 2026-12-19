package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.ping;
import static io.github.garima24112000.strata.engine.Cmd.readOnly;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** ADR-003, section 6: failure at seq F, read-only mode, and contract violations. */
class FailureTest {

    @Test
    void writesAtAndAfterFailedSeqGetErrors() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("a", "1"), set("a", "2"), set("b", "3"));
            h.sync();
            h.stage.releaseThrough(1);
            h.stage.failNow(); // failed from 2
            h.sync();
            assertEquals(List.of(Result.OK, uncertainWrite(2), uncertainWrite(2)), a.results());
            assertEquals(1, h.commitPoint());
            assertEquals(2, h.failurePoint());
        }
    }

    @Test
    void readOnlyReadsSeeCommittedState() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            a.send(set("k", "v2"));
            h.sync();
            h.stage.failNow();
            Client b = h.client();
            b.send(get("k"), exists("k"));
            h.sync();
            assertEquals(List.of(bulk("v1"), Cmd.integer(1)), b.results(), "read-only reads see state at F - 1");
            assertEquals(0, h.overlaySize());
        }
    }

    @Test
    void writesAreRejectedWithoutSeq() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            a.send(set("k", "v2"));
            h.sync();
            h.stage.failNow(); // failed from 2
            a.send(set("k", "v3"), del("k"), del("missing"), ping());
            h.sync();
            assertEquals(List.of(uncertainWrite(2), readOnly(2), readOnly(2), readOnly(2), Result.PONG), a.results());
            assertEquals(List.of(0L, 0L, 0L, 0L), a.replies().subList(1, 5).stream().map(Reply::seq).toList());
            assertEquals(List.of(1L, 2L), h.stage.submittedSeqs());
            assertEquals(2, h.lastAssigned());
        }
    }

    @Test
    void failedValueIsNeverSent() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(set("k", "FAILED"), get("k"));
            b.send(get("k"), exists("k"), del("k"));
            h.sync();
            h.stage.failNow();
            h.sync();
            List<Result> all = new ArrayList<>(a.results());
            all.addAll(b.results());
            assertEquals(5, all.size());
            for (Result r : all) {
                assertFalse(r.toString().contains("FAILED"), "a failed value was sent: " + r);
            }
            assertEquals(List.of(uncertainWrite(2), uncertainDependent(2)), a.results());
            assertEquals(List.of(uncertainDependent(2), uncertainDependent(2), uncertainWrite(2)), b.results(),
                    "b's DEL changed data (seq 3), so it is a write caught by the failure");
        }
    }

    @Test
    void commandsQueuedBeforeTheFailureAreHandledInReadOnlyMode() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            a.send(set("k", "v1"));
            h.sync();
            CountDownLatch release = blockExecutor(h);
            a.send(set("k", "v2"), get("k")); // queued behind the blocked task
            stage.listener.failedFrom(1, new IOException("disk"));
            release.countDown();
            h.sync();
            assertEquals(List.of(uncertainWrite(1), readOnly(1), Result.NIL), a.results());
        }
    }

    @Test
    void failureAfterCoalescedProgressAppliesTheCommittedPrefixFirst() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            for (int i = 1; i <= 12; i++) {
                a.send(set("k", "v" + i));
            }
            h.sync();
            CountDownLatch release = blockExecutor(h);
            stage.listener.committedThrough(5);
            stage.listener.committedThrough(9);
            stage.listener.failedFrom(10, new IOException("disk"));
            release.countDown();
            h.sync();
            assertEquals(9, h.commitPoint());
            assertEquals(10, h.failurePoint());
            List<Result> expected = new ArrayList<>();
            for (int i = 1; i <= 9; i++) {
                expected.add(Result.OK);
            }
            for (int i = 10; i <= 12; i++) {
                expected.add(uncertainWrite(10));
            }
            assertEquals(expected, a.results());
            Client b = h.client();
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(bulk("v9")), b.results());
        }
    }

    /**
     * The contract says F is the last reported "committed through" plus 1. A failure from F above
     * that would mean writes between them were never reported committed; acknowledging them would
     * be a false success. The server must stop instead (journal, step 2.3).
     */
    @Test
    void failureBeyondTheReportedProgressStopsTheServer() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            for (int i = 1; i <= 5; i++) {
                a.send(set("k", "v" + i));
            }
            h.sync();
            stage.listener.committedThrough(1);
            h.sync();
            stage.listener.failedFrom(4, new IOException("disk"));
            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertInstanceOf(CommandExecutor.ContractViolation.class, cause);
            assertEquals(List.of(Result.OK), a.results(), "writes 2 and 3 were never reported committed");
        }
    }

    @Test
    void failureWithNoProgressReportedBeforeItStopsTheServerUnlessItIsTheFirstSeq() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            a.send(set("k", "v1"), set("k", "v2"), set("k", "v3"));
            h.sync();
            stage.listener.failedFrom(3, new IOException("disk")); // nothing reported committed
            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertInstanceOf(CommandExecutor.ContractViolation.class, cause);
            assertEquals(List.of(), a.results());
        }
    }

    @Test
    void reportsAfterFailureStopTheServer() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            a.send(set("k", "v1"), set("k", "v2"));
            h.sync();
            stage.listener.failedFrom(1, new IOException("disk"));
            h.sync();
            stage.listener.committedThrough(2);
            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertInstanceOf(CommandExecutor.ContractViolation.class, cause);
            assertEquals(List.of(cause), h.fatals, "the fatal handler is told once");
            assertEquals(List.of(uncertainWrite(1), uncertainWrite(1)), a.results(), "nothing after the failure was released as a success");
        }
    }

    @Test
    void aSecondFailureStopsTheServer() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            h.client().send(set("k", "v1"));
            h.sync();
            stage.listener.failedFrom(1, new IOException("disk"));
            stage.listener.failedFrom(1, new IOException("again"));
            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertTrue(cause.getMessage().contains("second failure"), cause.getMessage());
        }
    }

    @Test
    void progressPastTheLastSubmittedSeqStopsTheServer() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        try (Harness h = new Harness(stage)) {
            Client a = h.client();
            a.send(set("k", "v1"));
            h.sync();
            stage.listener.committedThrough(2);
            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertInstanceOf(CommandExecutor.ContractViolation.class, cause);
            assertEquals(List.of(), a.replies(), "a reply that no correct report released must stay held");
        }
    }

    /** Occupies the executor until the returned latch is counted down. */
    private static CountDownLatch blockExecutor(Harness h) throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        h.executor.call(view -> {
            entered.countDown();
            try {
                if (!release.await(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new AssertionError("the test did not release the executor");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        if (!entered.await(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS)) {
            throw new AssertionError("the executor did not start the blocking task");
        }
        return release;
    }
}
