package io.github.garima24112000.strata.engine;

/**
 * A committed value with an expiry (ADR-009, section 4, "Memory per key"): only keys with an expiry
 * get this wrapper; a key without one is stored as its bare value array, list or hash. It knows its key (to remove
 * it from the map when sampled) and its slot in the volatile set (to remove it in O(1)).
 */
final class ExpiringValue implements CommittedStore.VolatileKey {
    /** A {@code byte[]}, a {@link ListValue} or a {@link HashValue}. */
    final Object value;
    final long at;
    final Key key;
    int slot = -1;

    ExpiringValue(Object value, long at, Key key) {
        this.value = value;
        this.at = at;
        this.key = key;
    }

    @Override
    public Key key() {
        return key;
    }

    @Override
    public long at() {
        return at;
    }
}
