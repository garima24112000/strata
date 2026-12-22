package io.github.garima24112000.strata.engine;

import java.util.Objects;

/**
 * One key's change in a write (ADR-009, section 7). The arrays are shared, never changed (ADR-003,
 * section 1a). Applying an effect never consults the clock (invariant E-1).
 */
public sealed interface Effect {

    /** The key this effect changes. */
    Key key();

    /**
     * The pending-write credit this effect holds until its write commits or fails (ADR-002, section 4):
     * its bytes (key, value, and 8 for an expiry), and {@link WriteCharge}'s fixed part for the key and
     * for each element. The write itself adds {@link WriteCharge#PER_WRITE} once.
     */
    long stagedBytes();

    /** Sets the key to {@code value} with expiry {@code at} ({@link Expiry#NONE} for none). */
    record Put(Key key, byte[] value, long at) implements Effect {
        public Put {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public long stagedBytes() {
            return WriteCharge.PER_KEY + key.length() + (long) value.length + (at == Expiry.NONE ? 0 : Long.BYTES);
        }
    }

    /** Removes the key. */
    record Delete(Key key) implements Effect {
        public Delete {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public long stagedBytes() {
            return WriteCharge.PER_KEY + (long) key.length();
        }
    }

    /**
     * Sets the expiry of the key's existing string to {@code at} ({@link Expiry#NONE}: {@code PERSIST}).
     * It carries no value, so applying it needs the entry to exist; ADR-009's removal rule (section
     * 3a) guarantees that it does.
     */
    record Expire(Key key, long at) implements Effect {
        public Expire {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public long stagedBytes() {
            return WriteCharge.PER_KEY + key.length() + (long) Long.BYTES;
        }
    }

    /**
     * The key holds the list {@code header} describes, with {@code elements} at the indexes from
     * {@code first} up (ADR-010, section 1). A push carries only what it pushed; a pop, {@code EXPIRE}
     * and {@code PERSIST} carry no element. A header whose generation is this write's own seq starts a
     * new list; otherwise the list of that generation must be there.
     */
    record ListWrite(Key key, ListHeader header, long first, byte[][] elements) implements Effect {
        private static final byte[][] NO_ELEMENTS = {};

        public ListWrite {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(header, "header");
            Objects.requireNonNull(elements, "elements");
        }

        /** A write of the header only. */
        public ListWrite(Key key, ListHeader header) {
            this(key, header, header.head(), NO_ELEMENTS);
        }

        /** Key and header; for a push also the first index and the elements (ADR-010, section 6). */
        @Override
        public long stagedBytes() {
            long bytes = WriteCharge.PER_KEY + key.length() + (long) ListHeader.STAGED_BYTES;
            if (elements.length > 0) {
                bytes += Long.BYTES;
                for (byte[] e : elements) {
                    bytes += WriteCharge.PER_ELEMENT + e.length;
                }
            }
            return bytes;
        }
    }

    /**
     * The key holds the hash {@code header} describes, after {@code fields[i]} took {@code values[i]} and
     * the fields {@code removed} went (ADR-010, section 1). It carries only what changes: each field
     * at most once over both; {@code EXPIRE} and {@code PERSIST} carry none. A header whose generation is this
     * write's own seq starts a new hash; otherwise the hash of that generation must be there.
     */
    record HashWrite(Key key, HashHeader header, Key[] fields, byte[][] values, Key[] removed) implements Effect {
        static final Key[] NO_FIELDS = {};
        static final byte[][] NO_VALUES = {};

        public HashWrite {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(header, "header");
            Objects.requireNonNull(removed, "removed");
            if (fields.length != values.length) {
                throw new IllegalArgumentException(fields.length + " fields with " + values.length + " values");
            }
        }

        /** A write of the header only. */
        public HashWrite(Key key, HashHeader header) {
            this(key, header, NO_FIELDS, NO_VALUES, NO_FIELDS);
        }

        /** Key, header, the names of the fields set and removed, and the values (ADR-010, section 6). */
        @Override
        public long stagedBytes() {
            long bytes = WriteCharge.PER_KEY + key.length() + (long) HashHeader.STAGED_BYTES;
            for (int i = 0; i < fields.length; i++) {
                bytes += WriteCharge.PER_FIELD + fields[i].length() + (long) values[i].length;
            }
            for (Key field : removed) {
                bytes += WriteCharge.PER_FIELD + field.length();
            }
            return bytes;
        }
    }
}
