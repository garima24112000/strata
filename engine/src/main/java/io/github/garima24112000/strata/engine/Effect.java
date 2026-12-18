package io.github.garima24112000.strata.engine;

import java.util.Objects;

/**
 * One key's change in a write: its new value, or a delete when {@code value} is null. The arrays
 * are shared, never changed (ADR-003, section 1a).
 */
public record Effect(Key key, byte[] value) {
    public Effect {
        Objects.requireNonNull(key, "key");
    }

    /** Whether this effect deletes the key. */
    public boolean isDelete() {
        return value == null;
    }
}
