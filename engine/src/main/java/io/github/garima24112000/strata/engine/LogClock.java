package io.github.garima24112000.strata.engine;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;

/** The monotonic time that the log's threads measure ages with, and wait by. Tests move it by hand. */
interface LogClock {
    long nanoTime();

    /** Waits for a signal, at most {@code nanos}. It may return earlier: the caller looks again. */
    void await(Condition condition, long nanos);

    LogClock SYSTEM = new LogClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void await(Condition condition, long nanos) {
            try {
                condition.await(nanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                // Nobody interrupts these threads. The flag must not stay set: it would close the log's file.
            }
        }
    };
}
