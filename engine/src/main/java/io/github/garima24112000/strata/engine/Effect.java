package io.github.garima24112000.strata.engine;

import java.util.Objects;

/**
 * One key's change in a write (ADR-009, section 7). The arrays are shared, never changed (ADR-003,
 * section 1a). Applying an effect never consults the clock (invariant E-1).
 */
public sealed interface Effect {

    /** The key this effect changes. */
    Key key();

    /** The bytes this effect stages (ADR-002, section 4): key, value, and 8 for an expiry. */
    long stagedBytes();

    /** Sets the key to {@code value} with expiry {@code at} ({@link Expiry#NONE} for none). */
    record Put(Key key, byte[] value, long at) implements Effect {
        public Put {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public long stagedBytes() {
            return key.length() + (long) value.length + (at == Expiry.NONE ? 0 : Long.BYTES);
        }
    }

    /** Removes the key. */
    record Delete(Key key) implements Effect {
        public Delete {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public long stagedBytes() {
            return key.length();
        }
    }

    /**
     * Sets the expiry of the key's existing entry to {@code at} ({@link Expiry#NONE}: {@code PERSIST}).
     * It carries no value, so applying it needs the entry to exist; ADR-009's removal rule (section
     * 3a) guarantees that it does.
     */
    record Expire(Key key, long at) implements Effect {
        public Expire {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public long stagedBytes() {
            return key.length() + (long) Long.BYTES;
        }
    }
}
