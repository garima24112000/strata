package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Stopping the executor while other threads submit and call: no call() future is left incomplete
 * and no accepted submit disappears without trace (ADR-003, section 9).
 *
 * <p>The race is narrow (between the "still accepting" check and the add), so each test runs many
 * rounds with several threads submitting as fast as they can while the executor stops.
 */
class ExecutorStopTest {
    private static final int ROUNDS = 400;
    private static final int THREADS = 6;
    private static ExecutorService pool;

    @BeforeAll
    static void startPool() {
        pool = Executors.newFixedThreadPool(THREADS);
    }

    @AfterAll
    static void stopPool() {
        pool.shutdownNow();
    }

    /** What one submitting thread did before it was turned away. */
    private record Work(List<CompletableFuture<Integer>> calls, long submits) {
    }

    @Test
    void everyCallCompletesAndEveryAcceptedSubmitRunsWhenCloseRacesWithThem() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            ImmediateCommitStage stage = new ImmediateCommitStage();
            CommandExecutor executor = new CommandExecutor(stage, t -> { });
            executor.start();
            AtomicLong released = new AtomicLong();
            ConcurrentLinkedQueue<Session> sessions = new ConcurrentLinkedQueue<>();
            List<Future<Work>> workers = startWorkers(executor, released, sessions);

            executor.close();
            stage.close();

            long submits = 0;
            for (Future<Work> worker : workers) {
                Work work = worker.get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
                submits += work.submits();
                for (CompletableFuture<Integer> call : work.calls()) {
                    assertEquals(1, awaitCall(call, round), "a call accepted before close runs");
                }
            }
            drain(sessions, released);
            assertEquals(submits, released.get(), "round " + round + ": every accepted submit was executed");
        }
    }

    @Test
    void everyCallCompletesAndLostSubmitsAreCountedWhenTheExecutorDies() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            ManualCommitStage stage = new ManualCommitStage();
            CommandExecutor executor = new CommandExecutor(stage, t -> { });
            executor.start();
            AtomicLong released = new AtomicLong();
            ConcurrentLinkedQueue<Session> sessions = new ConcurrentLinkedQueue<>();
            List<Future<Work>> workers = startWorkers(executor, released, sessions);

            // A report past the last assigned seq breaks the contract: the executor dies.
            stage.listener.committedThrough(Long.MAX_VALUE);
            Throwable cause = executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertInstanceOf(CommandExecutor.ContractViolation.class, cause);

            long submits = 0;
            for (Future<Work> worker : workers) {
                Work work = worker.get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
                submits += work.submits();
                for (CompletableFuture<Integer> call : work.calls()) {
                    try {
                        awaitCall(call, round);
                    } catch (ExecutionException e) {
                        assertInstanceOf(IllegalStateException.class, e.getCause(), "a call the executor never ran fails");
                    }
                }
            }
            executor.close();
            drain(sessions, released);
            assertEquals(submits, released.get() + executor.abandonedSubmissions(),
                    "round " + round + ": every accepted submit was either executed or counted as abandoned");
        }
    }

    /** Starts the submitting threads and returns once each has had at least one submit accepted. */
    private static List<Future<Work>> startWorkers(CommandExecutor executor, AtomicLong released,
            ConcurrentLinkedQueue<Session> sessions) {
        CountDownLatch started = new CountDownLatch(THREADS);
        List<Future<Work>> workers = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            workers.add(pool.submit(() -> {
                Session session = executor.openSession(() -> { });
                sessions.add(session);
                List<CompletableFuture<Integer>> calls = new ArrayList<>();
                long submits = 0;
                boolean first = true;
                try {
                    while (true) {
                        calls.add(executor.call(v -> 1));
                        executor.submit(session, new Command.Ping(null));
                        submits++;
                        if (first) {
                            started.countDown();
                            first = false;
                        }
                    }
                } catch (IllegalStateException turnedAway) {
                    if (first) {
                        started.countDown();
                    }
                }
                return new Work(calls, submits);
            }));
        }
        try {
            started.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        return workers;
    }

    private static int awaitCall(CompletableFuture<Integer> call, int round) throws ExecutionException, InterruptedException {
        try {
            return call.get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("round " + round + ": a call() future never completed", e);
        }
    }

    private static void drain(ConcurrentLinkedQueue<Session> sessions, AtomicLong released) {
        for (Session session : sessions) {
            while (session.pollReleased() != null) {
                released.incrementAndGet();
            }
        }
        assertTrue(released.get() >= 0);
    }
}
