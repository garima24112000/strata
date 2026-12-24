package io.github.garima24112000.strata.engine;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;

/** Stands still until a test moves it. Whoever waits by it looks again every millisecond of real time. */
final class ManualLogClock implements LogClock {
    private final AtomicLong now = new AtomicLong(1_000_000_000L);

    void advance(Duration by) {
        now.addAndGet(by.toNanos());
    }

    @Override
    public long nanoTime() {
        return now.get();
    }

    @Override
    public void await(Condition condition, long nanos) {
        try {
            condition.await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException("a log thread was interrupted", e);
        }
    }
}
