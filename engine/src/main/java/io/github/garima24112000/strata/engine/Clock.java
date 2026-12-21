package io.github.garima24112000.strata.engine;

/**
 * Where the executor's time comes from (ADR-009, section 1): wall-clock milliseconds since the epoch.
 * The executor reads it once per command and keeps a floor, so its own time never decreases.
 * Production uses {@link #SYSTEM}; tests and the manual server use {@code ManualClock} from the
 * engine's test fixtures, which is never on a production classpath.
 */
@FunctionalInterface
public interface Clock {

    /** {@code System.currentTimeMillis()}. */
    Clock SYSTEM = System::currentTimeMillis;

    /** The current wall-clock time in epoch milliseconds. May go backwards or jump. */
    long millis();
}
