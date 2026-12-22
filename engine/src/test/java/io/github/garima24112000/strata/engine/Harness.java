package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * An executor wired to a paused {@link ControllableCommitStage}, for deterministic tests: nothing
 * commits until the test releases it, and controls report on the test's thread, so after {@link
 * #sync()} the executor has processed every command and report sent before it.
 */
final class Harness implements AutoCloseable {
    static final Duration LIMIT = Duration.ofSeconds(10);

    /** The time the harness's clock starts at (epoch ms; any fixed value would do). */
    static final long START = 1_000_000_000L;

    /** The controllable stage, or null when the harness was built with another stage. */
    final ControllableCommitStage stage;
    /** The executor's clock: frozen at {@link #START} until a test moves it. */
    final ManualClock clock;
    private final CommitStage commitStage;
    final CommandExecutor executor;
    final List<Throwable> fatals = new CopyOnWriteArrayList<>();

    Harness() {
        this(ControllableCommitStage.paused());
    }

    Harness(CommitStage commitStage) {
        this(commitStage, settings(ManualClock.frozenAt(START)));
    }

    /**
     * {@code settings} must use a {@link ManualClock}. Tests get deterministic expiry: a fixed seed,
     * and an idle tick of one hour, so an idle executor runs no slice unless a test asks for one
     * ({@link CommandExecutor#expireSlices}) or a slice before it removed more than 25%.
     */
    Harness(CommitStage commitStage, ExecutorSettings settings) {
        this(commitStage, settings, StartState.empty());
    }

    /** As {@link #Harness(CommitStage, ExecutorSettings)}, with an executor that starts from {@code start}. */
    Harness(CommitStage commitStage, ExecutorSettings settings, StartState start) {
        this.commitStage = commitStage;
        this.stage = commitStage instanceof ControllableCommitStage c ? c : null;
        this.clock = (ManualClock) settings.clock();
        this.executor = new CommandExecutor(commitStage, fatals::add, settings, start);
        executor.start();
    }

    /** The settings {@link #Harness(CommitStage)} uses, with {@code clock}. */
    static ExecutorSettings settings(ManualClock clock) {
        return ExecutorSettings.defaults().withClock(clock).withSeed(42).withIdleTick(Duration.ofHours(1))
                .withLog(message -> { });
    }

    Client client() {
        return new Client(executor);
    }

    /** Runs {@code task} on the executor after everything sent so far, and returns its result. */
    <T> T view(Function<StoreView, T> task) {
        try {
            return executor.call(task).get(LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException e) {
            throw new AssertionError("executor task failed", e.getCause());
        } catch (TimeoutException e) {
            throw new AssertionError("executor did not answer within " + LIMIT, e);
        }
    }

    /** Waits until the executor has processed everything sent so far, and checks its invariants. */
    void sync() {
        assertEquals(List.of(), view(StoreView::invariantViolations), "invariant violations");
    }

    /**
     * Commits {@code count} writes ending with {@code key = value}: count - 1 writes to {@code key}
     * of filler values, then {@code value}. Afterwards L = C = count (when the engine started empty).
     */
    void commitInitial(String key, String value, int count) {
        Client setup = client();
        for (int i = 1; i < count; i++) {
            setup.send(Cmd.set(key, "filler" + i));
        }
        setup.send(Cmd.set(key, value));
        sync();
        stage.releaseAll();
        sync();
    }

    /** The committed entry for {@code key} (expired or not), or null. */
    StoreView.Entry committedEntry(String key) {
        return view(v -> v.committedEntries().get(Cmd.key(key)));
    }

    /** The overlay entry for {@code key}, or null. */
    StoreView.PendingEntry overlayEntry(String key) {
        return view(v -> v.overlay().get(Cmd.key(key)));
    }

    int volatileCount() {
        return view(StoreView::volatileCount);
    }

    StoreView.ExpiryStats expiryStats() {
        return view(StoreView::expiryStats);
    }

    /** Runs {@code n} expiry slices on the executor now and returns their counts. */
    List<StoreView.Slice> slices(int n) {
        try {
            return executor.expireSlices(n).get(LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("expiry slices failed", e);
        }
    }

    /** The records submitted to the stage, in order (paused stage only). */
    List<CommitRecord> submitted() {
        return stage.submittedRecords();
    }

    int held(Client c) {
        return view(v -> v.heldReplies(c.session));
    }

    long overlaySeq(String key) {
        return view(v -> v.overlay().get(Cmd.key(key)).seq());
    }

    int overlaySize() {
        return view(v -> v.overlay().size());
    }

    int committedSize() {
        return view(v -> v.committed().size());
    }

    long failurePoint() {
        return view(StoreView::failurePoint);
    }

    long commitPoint() {
        return view(StoreView::commitPoint);
    }

    long lastAssigned() {
        return view(StoreView::lastAssigned);
    }

    /** Shuts down the executor, which closes the commit stage in the right order (ADR-002, section 6). */
    @Override
    public void close() {
        executor.close();
    }
}
