package io.github.garima24112000.strata.engine;

/**
 * The fixed part of a write's pending-write credit (ADR-002, section 4; ADR-010, section 2). A pending
 * write holds far more heap than the bytes of its keys and values: its record, effects, ticket, reply
 * slot and overlay entry, and the headers of its small arrays. Each write is charged for them until
 * it commits or fails, on top of those bytes, so the credit runs out before the heap does.
 *
 * <p>The figures are at least 29% above the most heap measured for any small write (results log,
 * 2026-12-22). {@code PendingWriteChargeTest} measures the live heap again on every build and fails if
 * a write holds more than it is charged.
 */
final class WriteCharge {
    /** Every write: its record, ticket, command and held reply. */
    static final int PER_WRITE = 832;
    /** Every key it changes: the key, its effect and its overlay entry. */
    static final int PER_KEY = 384;
    /** Every list element it pushes: the header, padding and references of the element's array. */
    static final int PER_ELEMENT = 48;
    /** Every hash field it sets or removes: the name, the change in the overlay, the array headers. */
    static final int PER_FIELD = 192;

    private WriteCharge() {
    }
}
