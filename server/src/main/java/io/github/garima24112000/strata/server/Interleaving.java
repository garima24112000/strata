package io.github.garima24112000.strata.server;

/**
 * Named points in code that other threads race with, where a test can run another thread's step
 * at exactly that point (ADR-001, sections 3 and 4: {@code LoopWakeupsTest},
 * {@code ParkAgainstReleaseTest}). Production code always uses {@link #NONE}.
 */
@FunctionalInterface
interface Interleaving {
    Interleaving NONE = point -> { };

    void at(String point);
}
