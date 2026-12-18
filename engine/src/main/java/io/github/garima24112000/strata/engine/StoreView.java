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

    /** Committed state. */
    Map<Key, byte[]> committed();

    /** The number of replies the session's gate holds (executed, not yet released). */
    int heldReplies(Session session);

    /** Broken invariants (ADR-003, section 9, invariants 2, 3 and 7), as text; empty if none. */
    List<String> invariantViolations();

    /** An overlay entry: the pending write's seq and the key's value, or null for a delete. */
    record PendingEntry(long seq, byte[] value) {
    }
}
