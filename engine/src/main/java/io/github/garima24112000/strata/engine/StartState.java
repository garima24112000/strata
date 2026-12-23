package io.github.garima24112000.strata.engine;

import java.util.Objects;

/**
 * What an executor starts from (ADR-010, section 9). Empty until Section 6, whose recovery builds
 * one by applying every logged record to a store.
 *
 * @param store committed state after every write with seq at most {@code lastSeq}
 * @param lastSeq the last seq in the store: L and C start here, and the first new write gets the
 *     next one. The commit stage must continue from the same seq
 * @param lastTime the highest time of any record applied: the executor's time starts here, so record
 *     times never decrease across a restart (ADR-009, E-4). 0 if there is none
 */
public record StartState(CommittedStore store, long lastSeq, long lastTime) {
    public StartState {
        Objects.requireNonNull(store, "store");
        if (lastSeq < 0 || lastTime < 0) {
            throw new IllegalArgumentException("last seq " + lastSeq + " and last time " + lastTime + " must not be negative");
        }
    }

    /** No data, no writes yet. */
    public static StartState empty() {
        return new StartState(new CommittedState(), 0, 0);
    }
}
