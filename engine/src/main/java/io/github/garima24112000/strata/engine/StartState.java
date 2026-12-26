package io.github.garima24112000.strata.engine;

import java.util.Objects;

/**
 * What an executor starts from (ADR-010, section 9). Recovery builds one by applying
 * every logged record to a store ({@link DurableLog}).
 *
 * @param store committed state after every write with seq at most {@code lastSeq}
 * @param lastSeq the last seq in the store: L and C start here, and the first new write gets the
 *     next one. The commit stage must continue from the same seq
 * @param lastTime the highest time of any record applied: the executor's time starts here, so record
 *     times never decrease across a restart (ADR-009, E-4). 0 if there is none. Not below the manifest's clock floor
 *     (ADR-011, section 7)
 * @param memtables the changes that are in no table yet; the executor adds to them at each commit. Null if none are kept: then
 *     nothing is written into tables
 */
public record StartState(CommittedStore store, long lastSeq, long lastTime, Memtables memtables) {
    public StartState {
        Objects.requireNonNull(store, "store");
        if (lastSeq < 0 || lastTime < 0) {
            throw new IllegalArgumentException("last seq " + lastSeq + " and last time " + lastTime + " must not be negative");
        }
    }

    /** Without memtables. */
    public StartState(CommittedStore store, long lastSeq, long lastTime) {
        this(store, lastSeq, lastTime, null);
    }

    /** The same with memtables that no one writes into tables: for tests without a disk. */
    StartState withMemtables(MemtableLimits limits) {
        return new StartState(store, lastSeq, lastTime, limits == null ? null : new Memtables(limits, store, new Memtable(lastSeq + 1), null));
    }

    /** No data, no writes yet. */
    public static StartState empty() {
        return new StartState(new CommittedState(), 0, 0);
    }
}
