package io.github.garima24112000.strata.engine;

/**
 * The fixed part of what a memtable's entries are charged (ADR-011, section 1), on top of the bytes of their keys, fields, values
 * and elements. A memtable shares those arrays with the in-memory map, but it can be the last one that holds them: after an
 * overwrite, a delete or a pop. So it is charged for all of them, with the headers and padding of the arrays.
 *
 * <p>{@code MemtableChargeTest} measures the live heap on every build and fails if a memtable holds more than it is charged.
 */
final class MemtableCharge {
    /** Every key: its place in the map, the key, and a string, a delete marker or the start of a list or a hash. */
    static final int PER_KEY = 192;
    /** Every list and hash: its header, and a hash's own map. */
    static final int PER_COLLECTION = 96;
    /** Every push to a list: the run, and the array of its elements. */
    static final int PER_RUN = 80;
    /** Every list element: its reference, and the header and padding of its array. */
    static final int PER_ELEMENT = 32;
    /** Every hash field, set or removed: its place in the hash's map, the name, its seq. */
    static final int PER_FIELD = 192;

    private MemtableCharge() {
    }
}
