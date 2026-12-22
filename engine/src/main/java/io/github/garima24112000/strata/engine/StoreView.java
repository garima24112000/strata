package io.github.garima24112000.strata.engine;

import java.util.List;
import java.util.Map;

/**
 * A read-only view of the executor's state, given to a task run with {@link CommandExecutor#call}.
 * Valid only while that task runs, on the executor thread. The maps and lists it returns are
 * copies. Used by tests, the manual test server's status line, and later by {@code INFO}.
 */
public interface StoreView {

    /** C: every write with seq at most this is committed. */
    long commitPoint();

    /** L: the highest seq assigned. */
    long lastAssigned();

    /** F: the first seq that failed, or 0 if none has. */
    long failurePoint();

    /** Whether the engine is read-only (a failure happened). */
    default boolean readOnly() {
        return failurePoint() != 0;
    }

    /** The seqs in the pending log, in order. */
    List<Long> pendingSeqs();

    /** The pending overlay: each key's latest pending entry. */
    Map<Key, PendingEntry> overlay();

    /**
     * Committed state: each key's string (null for a key that holds a list or a hash), including entries that have expired but are not yet
     * removed (ADR-009, section 3a: they are absent to every reader).
     */
    Map<Key, byte[]> committed();

    /** Committed state with each entry's expiry ({@link Expiry#NONE} for none). */
    Map<Key, Entry> committedEntries();

    /**
     * The executor's time: the floored clock reading of the last command executed (or of the last
     * idle expiry slice), in epoch milliseconds (ADR-009, section 1).
     */
    long now();

    /** The number of committed entries with an expiry (the volatile set, ADR-009, section 4). */
    int volatileCount();

    /** Totals of active expiry since start (ADR-009, section 4). */
    ExpiryStats expiryStats();

    /** The number of replies the session's gate holds (executed, not yet released). */
    int heldReplies(Session session);

    /** Broken invariants (ADR-003, section 9, invariants 2, 3 and 7), as text; empty if none. */
    List<String> invariantViolations();

    /**
     * An overlay entry: the latest pending write's seq, and the key's resulting string, list or hash (all
     * null for a delete) and expiry ({@link Expiry#NONE} for none).
     */
    record PendingEntry(long seq, byte[] value, ListEntry list, HashEntry hash, long at) {
        public boolean deleted() {
            return value == null && list == null && hash == null;
        }
    }

    /** A committed entry: its string, list or hash, and expiry ({@link Expiry#NONE} for none). */
    record Entry(byte[] value, ListEntry list, HashEntry hash, long at) {
    }

    /** A whole list, copied for the view: its generation, the index of its first element, its elements. */
    record ListEntry(long generation, long head, List<byte[]> elements) {
    }

    /** A whole hash, copied for the view: its generation, and its fields with their values. */
    record HashEntry(long generation, Map<Key, byte[]> fields) {
    }

    /**
     * Active expiry since start: slices run, entries examined, removed, and found expired but
     * blocked (ADR-009, section 4); expired entries removed by reads (lazy expiry); and the most
     * slices the executor ran between two checks of its inbox (slices asked for with
     * {@link CommandExecutor#expireSlices} not counted).
     */
    record ExpiryStats(long slices, long examined, long removed, long blocked, long lazilyRemoved,
            int mostSlicesBetweenInboxChecks) {
    }

    /** One slice's counts, returned by {@link CommandExecutor#expireSlices}. */
    record Slice(int examined, int removed, int blocked) {
    }
}
