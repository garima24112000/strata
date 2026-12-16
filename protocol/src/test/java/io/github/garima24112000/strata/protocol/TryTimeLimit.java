package io.github.garima24112000.strata.protocol;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A time limit for one try of a jqwik property, so a parser that loops forever fails the property
 * instead of hanging the build. jqwik has no time limit of its own, and it keeps per-property state
 * in thread-locals, so a whole property cannot be moved to another thread; instead each try's
 * parser work runs here, on a daemon worker thread, while the property's own thread waits.
 *
 * <p>A thread stuck in a loop cannot be stopped. After a try overruns, every later try of the same
 * property fails at once (jqwik would otherwise wait the full limit again for each shrinking step);
 * {@link PropertyLimitsHook} clears that state when the next property starts. The stuck thread is a
 * daemon, so it does not keep the test JVM alive.
 */
final class TryTimeLimit {
    static final Duration PER_TRY = Duration.ofSeconds(10);
    static final String MARKER = "time limit exceeded";

    private static final ExecutorService WORKERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "property-try");
        t.setDaemon(true);
        return t;
    });

    private static volatile String overran;

    private TryTimeLimit() {
    }

    /** Thrown when a try overruns; jqwik reports it as the property's failure. */
    static final class Exceeded extends AssertionError {
        private static final long serialVersionUID = 1L;

        Exceeded(String message) {
            super(message);
        }
    }

    /** Runs {@code work} with the per-try limit and returns its result or rethrows what it threw. */
    static <T> T run(Callable<T> work) {
        String earlier = overran;
        if (earlier != null) {
            throw new Exceeded(MARKER + " earlier in this property (" + earlier + "); later tries are not run");
        }
        Future<T> future = WORKERS.submit(work);
        try {
            return future.get(PER_TRY.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            overran = "a try ran longer than " + PER_TRY.toSeconds() + " s";
            throw new Exceeded(MARKER + ": a try ran longer than " + PER_TRY.toSeconds()
                    + " s (an endless loop?). The sample that overran is jqwik's original sample;"
                    + " any shrunk sample after it fails only because later tries are not run.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException r) {
                throw r;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new AssertionError(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for a try", e);
        }
    }

    /** Called when a property starts. */
    static void reset() {
        overran = null;
    }
}
