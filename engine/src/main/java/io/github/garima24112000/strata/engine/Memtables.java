package io.github.garima24112000.strata.engine;

import java.util.ArrayDeque;

/**
 * The active memtable, and the frozen ones that wait to be written into tables (ADR-011, section 1). Their ranges of seqs join
 * without a gap. Nothing writes tables yet, so a frozen memtable stays until its owner takes it out. Executor thread only.
 */
final class Memtables {
    private final MemtableLimits limits;
    private final CommittedStore committed;
    private final ArrayDeque<Memtable> frozen = new ArrayDeque<>();
    private Memtable active;

    /** @param lastSeq the last seq already in {@code committed}: the first memtable begins with the next one */
    Memtables(MemtableLimits limits, CommittedStore committed, long lastSeq) {
        this.limits = limits;
        this.committed = committed;
        this.active = new Memtable(lastSeq + 1);
    }

    /** Adds a record that the committed store has just applied. A memtable is frozen only here, behind a whole record. */
    void apply(CommitRecord record) {
        active.apply(record, committed);
        if (active.charge() >= limits.chargeBytes() || active.logBytes() >= limits.logBytes()) {
            freeze();
        }
    }

    /** The active memtable no longer changes, and a new one takes its place. Does nothing if it is empty. */
    void freeze() {
        if (!active.isEmpty()) {
            frozen.addLast(active);
            active = new Memtable(active.lastSeq() + 1);
        }
    }

    Memtable active() {
        return active;
    }

    /** The frozen memtables, the oldest first. */
    ArrayDeque<Memtable> frozen() {
        return frozen;
    }
}
