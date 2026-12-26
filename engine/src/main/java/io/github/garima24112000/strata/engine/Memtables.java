package io.github.garima24112000.strata.engine;

import java.util.ArrayDeque;

/**
 * The active memtable, and what becomes of the frozen ones (ADR-011, section 1). Their ranges of seqs join without a gap. Used by the
 * start until the log is read, and then by the executor thread only.
 */
final class Memtables {
    private final MemtableLimits limits;
    private final CommittedStore committed;
    /** Writes the frozen ones into tables, or null in tests without a disk. */
    private final Flusher flusher;
    /** Without a flusher they stay here, the oldest first. */
    private final ArrayDeque<Memtable> frozen = new ArrayDeque<>();
    private Memtable active;

    /**
     * @param active has the changes that are in {@code committed} and in no table yet; empty, or from the start's replay
     * @param flusher null to keep the frozen memtables here
     */
    Memtables(MemtableLimits limits, CommittedStore committed, Memtable active, Flusher flusher) {
        this.limits = limits;
        this.committed = committed;
        this.flusher = flusher;
        this.active = active;
    }

    /** Adds a record that the committed store has just applied. */
    void apply(CommitRecord record) {
        active.apply(record, committed);
    }

    /**
     * Whether the active memtable is to be frozen now: it has reached a limit, and not too many frozen ones wait. If they do, this
     * closes the gate for the log (ADR-011, section 1). Asked behind a whole record, never inside one.
     */
    boolean mustFreeze() {
        return isFull() && (flusher == null || flusher.hasRoom());
    }

    /** Whether the active memtable has reached a limit. */
    private boolean isFull() {
        return active.charge() >= limits.chargeBytes() || active.logBytes() >= limits.logBytes();
    }

    /**
     * The active memtable no longer changes, and a new one takes its place. Does nothing if it is empty.
     *
     * @param expiryTime the time of the first record behind it, or if there is none yet, a time that no later record can be before
     *     (ADR-009, E-5)
     */
    void freeze(long expiryTime) {
        if (active.isEmpty()) {
            return;
        }
        Memtable full = active;
        full.freeze(expiryTime);
        active = new Memtable(full.lastSeq() + 1);
        if (flusher != null) {
            flusher.add(full);
        } else {
            frozen.addLast(full);
        }
    }

    /** What all memtables are charged that are not in an installed table. */
    long charge() {
        return active.charge() + (flusher != null ? flusher.charge() : frozen.stream().mapToLong(Memtable::charge).sum());
    }

    Memtable active() {
        return active;
    }

    /** The frozen memtables that nobody writes into tables, the oldest first. */
    ArrayDeque<Memtable> frozen() {
        return frozen;
    }
}
