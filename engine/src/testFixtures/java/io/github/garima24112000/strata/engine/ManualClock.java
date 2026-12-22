package io.github.garima24112000.strata.engine;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A clock that tests and the manual server control (ADR-009, section 1). Test fixtures only: never
 * on a production classpath (ProductionClasspathTest).
 *
 * <p>It either follows the wall clock ("real") or stands at a set time ("frozen"). While frozen,
 * {@link #set}, {@link #advance} and {@link #back} move it; {@link #back} can take it below a time
 * already read, to test the executor's floor. In tick mode every reading returns the current time
 * and then adds 1 ms, so two readings never agree: a command that reads the clock twice is caught.
 * Thread-safe; any thread.
 */
public final class ManualClock implements Clock {
    private final AtomicLong time;
    private final AtomicBoolean real;
    private final AtomicBoolean tick = new AtomicBoolean();
    private final AtomicLong readings = new AtomicLong();

    private ManualClock(long time, boolean real) {
        this.time = new AtomicLong(time);
        this.real = new AtomicBoolean(real);
    }

    /** A clock frozen at {@code millis}. */
    public static ManualClock frozenAt(long millis) {
        requireNotNegative(millis);
        return new ManualClock(millis, false);
    }

    /** A clock that follows the wall clock until {@link #freeze} is called. */
    public static ManualClock real() {
        return new ManualClock(System.currentTimeMillis(), true);
    }

    @Override
    public long millis() {
        readings.incrementAndGet();
        if (real.get()) {
            return System.currentTimeMillis();
        }
        return tick.get() ? time.getAndIncrement() : time.get();
    }

    /** How many times the clock was read. */
    public long readings() {
        return readings.get();
    }

    /** The time a reading would return now, without counting as a reading or ticking. */
    public long peek() {
        return real.get() ? System.currentTimeMillis() : time.get();
    }

    /** Whether it follows the wall clock. */
    public boolean isReal() {
        return real.get();
    }

    /** Stops at the current time. */
    public void freeze() {
        if (real.compareAndSet(true, false)) {
            time.set(System.currentTimeMillis());
        }
    }

    /** Follows the wall clock again. */
    public void followWallClock() {
        real.set(true);
    }

    /** Freezes, then stands at {@code millis}. */
    public void set(long millis) {
        requireNotNegative(millis);
        freeze();
        time.set(millis);
    }

    /** Freezes, then moves forward by {@code millis}. */
    public void advance(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("advance needs a positive number; use back to go backwards");
        }
        freeze();
        time.addAndGet(millis);
    }

    /** Freezes, then moves backward by {@code millis} (never below 0). */
    public void back(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("back needs a positive number");
        }
        freeze();
        time.updateAndGet(t -> {
            if (t - millis < 0) {
                throw new IllegalArgumentException("the clock cannot go below 0");
            }
            return t - millis;
        });
    }

    /** In tick mode, every reading adds 1 ms after it is taken (the clock must be frozen). */
    public void tickPerReading(boolean on) {
        freeze();
        tick.set(on);
    }

    private static void requireNotNegative(long millis) {
        if (millis < 0) {
            throw new IllegalArgumentException("clock times are never negative: " + millis);
        }
    }
}
