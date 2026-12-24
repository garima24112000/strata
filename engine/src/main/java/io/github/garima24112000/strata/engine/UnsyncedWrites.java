package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.LogPosition;
import java.util.ArrayDeque;

/**
 * The acknowledged writes that are not synced: how many bytes they take, and how old the oldest is (ADR-004, section 6).
 * The commit stage's lock guards it.
 */
final class UnsyncedWrites {
    private record Batch(long seq, long reportedAt) {
    }

    private final ArrayDeque<Batch> batches = new ArrayDeque<>();
    private LogPosition acknowledged;
    private LogPosition durable;
    private long maxBytes;
    private long maxAge;

    UnsyncedWrites(LogPosition start) {
        acknowledged = start;
        durable = start;
    }

    /** Everything up to {@code through} is acknowledged now. */
    void acknowledged(LogPosition through, long now) {
        acknowledged = through;
        if (through.seq() > durable.seq()) {
            batches.add(new Batch(through.seq(), now));
        }
        maxBytes = Math.max(maxBytes, bytes());
    }

    /** Everything up to {@code through} is synced; some of it may not be acknowledged yet. */
    void synced(LogPosition through, long now) {
        maxAge = maxAge(now);
        durable = through;
        while (!batches.isEmpty() && batches.peek().seq() <= through.seq()) {
            batches.remove();
        }
    }

    long bytes() {
        return Math.max(0, acknowledged.bytes() - durable.bytes());
    }

    long maxBytes() {
        return maxBytes;
    }

    boolean isEmpty() {
        return batches.isEmpty();
    }

    /** Nanoseconds since the oldest of them was acknowledged, 0 if there is none. */
    long age(long now) {
        return batches.isEmpty() ? 0 : now - batches.peek().reportedAt();
    }

    long maxAge(long now) {
        return Math.max(maxAge, age(now));
    }

    long acknowledgedSeq() {
        return acknowledged.seq();
    }

    long durableSeq() {
        return durable.seq();
    }
}
