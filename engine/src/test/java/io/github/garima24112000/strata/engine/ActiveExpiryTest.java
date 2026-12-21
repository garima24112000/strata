package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.pexpire;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setPx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, sections 3a and 4: active and lazy expiry. Counted in commands, slices and keys; only the
 * tests of the idle tick itself wait on real time.
 */
class ActiveExpiryTest {
    private static final long S = Harness.START;

    /** A session that drops its replies, for tests with many commands. */
    private static Session quiet(Harness h) {
        Session[] holder = new Session[1];
        holder[0] = h.executor.openSession(() -> {
            while (holder[0] != null && holder[0].pollReleased() != null) {
                // dropped
            }
        });
        return holder[0];
    }

    /** {@code n} keys {@code prefix<i>} with {@code PX ms}, committed. */
    private static void commitKeys(Harness h, String prefix, int n, long ms) {
        Session s = quiet(h);
        for (int i = 0; i < n; i++) {
            h.executor.submit(s, setPx(prefix + i, "v", ms));
        }
        h.sync();
        h.stage.releaseAll();
        h.sync();
    }

    @Test
    void oneSliceExaminesAtMostTheBudget() {
        try (Harness h = new Harness()) {
            commitKeys(h, "k", 100_000, 10);
            h.clock.advance(100); // every key expired at once
            StoreView.Slice slice = h.slices(1).get(0);
            assertTrue(slice.examined() <= 32, slice.toString());
            assertTrue(slice.removed() <= 32, slice.toString());
            assertEquals(32, slice.removed(), "every sample was expired and removable");
        }
    }

    /**
     * A 1,000,000-key backlog is removed by idle slices run back to back, and the executor checks
     * its inbox between every two slices: a command waits for at most one slice (counted by the
     * executor), and commands sent meanwhile are executed before the backlog is gone.
     */
    @Test
    void commandsAreServedBetweenSlicesDuringAMassExpiry() throws Exception {
        try (Harness h = new Harness()) {
            commitKeys(h, "k", 1_000_000, 10);
            h.clock.advance(100);
            h.slices(1); // removes 32 of 32: the idle executor now runs slices back to back
            Client c = h.client();
            int served = 0;
            int servedDuringBacklog = 0;
            while (served < 1_000) {
                c.send(get("absent"));
                int left = h.view(StoreView::volatileCount); // a call is an inbox item like a command
                served++;
                if (left > 0) {
                    servedDuringBacklog++;
                } else {
                    break;
                }
            }
            long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (h.volatileCount() > 0) {
                assertTrue(System.nanoTime() < end, "the backlog was never removed");
                Thread.sleep(5);
            }
            StoreView.ExpiryStats stats = h.expiryStats();
            assertEquals(1, stats.mostSlicesBetweenInboxChecks(), stats.toString());
            assertTrue(servedDuringBacklog > 0, "no command ran while the backlog was being removed");
            assertEquals(1_000_000, stats.removed(), stats.toString());
        }
    }

    /** E-2: a committed expired entry whose key has an overlay entry stays, though the rule's time test allows it. */
    @Test
    void aKeyWithAPendingWriteIsNeverRemoved() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("k", "v", 10));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            h.clock.advance(50); // k expired at S + 10
            c.send(set("k", "v2")); // pending, executed at S + 50: after k's expiry, so only E-2 protects k
            h.sync();
            List<StoreView.Slice> slices = h.slices(3);
            assertEquals(0, slices.stream().mapToInt(StoreView.Slice::removed).sum(), slices.toString());
            assertTrue(slices.stream().allMatch(sl -> sl.blocked() == sl.examined()), slices.toString());
            c.send(get("k"));
            h.sync();
            assertNotNull(h.committedEntry("k"), "the committed entry of a key with a pending write was removed");
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, Result.OK, bulk("v2")), c.results());
        }
    }

    /** Section 3a: the leader keeps an expired entry while a pending record executed at or before its expiry exists. */
    @Test
    void anExpiredEntryOlderThanAPendingRecordIsKept() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("k", "v", 5)); // seq 1, at = S + 5
            h.sync();
            h.stage.releaseAll();
            h.sync();
            h.clock.advance(3);
            c.send(set("other", "x")); // seq 2, executed at S + 3: before k's expiry; pending
            h.sync();
            h.clock.advance(10); // S + 13: k has expired
            c.send(get("k"));
            h.sync();
            List<StoreView.Slice> slices = h.slices(2);
            assertNotNull(h.committedEntry("k"), "removed while a record executed before its expiry was pending");
            assertEquals(0, slices.stream().mapToInt(StoreView.Slice::removed).sum(), slices.toString());
            assertTrue(slices.stream().allMatch(sl -> sl.blocked() == sl.examined()), slices.toString());
            h.stage.releaseAll();
            c.send(get("k")); // now every record still to come is later than S + 5
            h.sync();
            assertNull(h.committedEntry("k"));
            assertEquals(List.of(Result.OK, Result.OK, Result.NIL, Result.NIL), c.results());
        }
    }

    /**
     * E-1: a Put whose expiry has passed is applied at commit; the Expire after it finds the entry.
     * A command runs after the clock moves, so that the executor's own time, not only the clock, is
     * past the Put's expiry when the commit is applied (planted E18 compares with that time).
     */
    @Test
    void commitApplicationIgnoresTheClock() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setPx("k", "v", 10), pexpire("k", 1_000)); // seqs 1 and 2, both pending
            h.sync();
            h.clock.advance(100); // the Put's expiry (S + 10) has passed before it commits
            Client other = h.client();
            other.send(Cmd.ping()); // the executor reads the clock: its time is now S + 100
            h.sync();
            assertEquals(S + 100, (long) h.view(StoreView::now));
            h.stage.releaseAll();
            c.send(get("k"));
            h.sync();
            assertEquals(List.of(), h.fatals, "the executor stopped");
            assertEquals(new StoreView.Entry(Cmd.bytes("v"), S + 1_000).at(), h.committedEntry("k").at());
            assertEquals(List.of(Result.OK, Cmd.integer(1), bulk("v")), c.results());
        }
    }

    /** The idle tick itself: the test's own timed wait is the check (planted E6: an untimed park). */
    @Test
    void anIdleExecutorRemovesExpiredKeys() throws Exception {
        ExecutorSettings settings = Harness.settings(ManualClock.frozenAt(S)).withIdleTick(Duration.ofMillis(10));
        try (Harness h = new Harness(ControllableCommitStage.paused(), settings)) {
            commitKeys(h, "k", 100, 10);
            h.clock.advance(100); // no command follows: only the idle executor can remove them
            long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (h.volatileCount() > 0) {
                assertTrue(System.nanoTime() < end, "the idle executor removed nothing: " + h.expiryStats());
                Thread.sleep(5);
            }
        }
    }

    @Test
    void noTimedParkWithoutExpiringKeys() throws Exception {
        ExecutorSettings settings = Harness.settings(ManualClock.frozenAt(S)).withIdleTick(Duration.ofMillis(10));
        try (Harness h = new Harness(ControllableCommitStage.paused(), settings)) {
            Client c = h.client();
            c.send(set("k", "v"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            Thread.sleep(200); // 20 ticks
            assertEquals(0, h.expiryStats().slices(), "slices ran with no key that can expire");
            c.send(setPx("j", "v", 60_000));
            h.sync();
            h.stage.releaseAll();
            long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (h.expiryStats().slices() == 0) {
                assertTrue(System.nanoTime() < end, "no timed park with a key that can expire");
                Thread.sleep(5);
            }
        }
    }

    /**
     * Change 1 (ADR-009, section 4): with one new expiring key per command and a never-idle executor,
     * the keys held level off at about V · 8 / (32 - 8) expired above V live. The executor is given
     * every command before it runs any; the clock moves 1 ms per reading, so time is counted in
     * commands. V = 10,000 (TTL 10,000 ms). The count is every key the executor holds: the volatile
     * set (committed) plus the overlay (pending). The bound is 14,000 against about 13,333 expected
     * (the run is deterministic and holds 13,364 and 13,360; results log, 2026-12-20), so a
     * regression of about 5% is caught. Planted E20: one slice per 100 commands.
     *
     * <p>Commits are part of the inbox too: the stage is paused, and after every 64 commands a call
     * on the executor releases everything submitted so far, so writes stay pending for at most 64
     * commands whatever the threads' scheduling. (A stage committing on its own thread made the
     * pending log, which blocks removal, as long as that thread's lag: the count grew past the bound
     * under CPU load.) With the fixed seed the run is deterministic.
     */
    @Test
    void expiredKeysHeldLevelOffUnderSteadyCreation() throws Exception {
        ManualClock clock = ManualClock.frozenAt(S);
        try (Harness h = new Harness(ControllableCommitStage.paused(), Harness.settings(clock))) {
            clock.tickPerReading(true);
            Session s = quiet(h);
            CountDownLatch go = new CountDownLatch(1);
            h.executor.call(v -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
            int v = 10_000;
            CompletableFuture<int[]> at100k = null;
            CompletableFuture<int[]> at300k = null;
            for (int i = 1; i <= 300_000; i++) {
                h.executor.submit(s, setPx("k" + i, "v", v));
                if (i % 64 == 0) {
                    h.executor.call(view -> {
                        h.stage.releaseAll(); // reports at once, on this thread; applied at the executor's next turn
                        return null;
                    });
                }
                if (i == 100_000) {
                    at100k = h.executor.call(view -> new int[] {view.volatileCount() + view.overlay().size()});
                } else if (i == 300_000) {
                    at300k = h.executor.call(view -> new int[] {view.volatileCount() + view.overlay().size()});
                }
            }
            go.countDown();
            int first = at100k.get(30, TimeUnit.SECONDS)[0];
            int second = at300k.get(30, TimeUnit.SECONDS)[0];
            StoreView.ExpiryStats stats = h.expiryStats();
            String context = "held after 100,000 commands: " + first + ", after 300,000: " + second + "; " + stats;
            int bound = 14_000;
            assertTrue(first <= bound, context);
            assertTrue(second <= bound, context);
            assertTrue(second - first <= 1_024, context);
            assertEquals(List.of(), h.fatals);
            System.out.println("expiredKeysHeldLevelOffUnderSteadyCreation: " + context);
        }
    }

    /**
     * Section 4: when a slice removes nothing because every expired key it found is blocked (here by
     * pending writes to those keys), no slice runs until the commit point moves, under load and idle
     * (planted E24: slices keep running, one probe per 1,024 commands and one per idle tick). The idle
     * half waits 20 ticks of 10 ms: the idle tick is real time, and that is what it tests.
     */
    @Test
    void noSlicesWhileEveryExpiredKeyIsBlocked() throws Exception {
        ExecutorSettings settings = Harness.settings(ManualClock.frozenAt(S)).withIdleTick(Duration.ofMillis(10));
        try (Harness h = new Harness(ControllableCommitStage.paused(), settings)) {
            commitKeys(h, "k", 100, 10);
            Session s = quiet(h);
            for (int i = 0; i < 100; i++) {
                h.executor.submit(s, set("k" + i, "new")); // pending, sent while every key is live
            }
            h.sync();
            assertEquals(100, h.volatileCount(), "nothing expired yet, so nothing was removed");
            h.clock.advance(50); // all 100 expired; each has a pending write, so each is blocked (E-2)
            h.sync();
            long before = h.expiryStats().slices();
            for (int i = 0; i < 5_000; i++) {
                h.executor.submit(s, Cmd.ping());
            }
            h.sync();
            StoreView.ExpiryStats during = h.expiryStats();
            assertTrue(during.slices() - before <= 1, "slices ran while nothing could be removed: " + during);
            Thread.sleep(200); // idle: 20 ticks
            StoreView.ExpiryStats idle = h.expiryStats();
            assertEquals(during.slices(), idle.slices(), "idle slices ran while nothing could be removed: " + idle);
            h.stage.releaseAll(); // the pending writes commit (without expiry): nothing is blocked any more
            h.sync();
            assertEquals(0, h.volatileCount());
        }
    }
}
