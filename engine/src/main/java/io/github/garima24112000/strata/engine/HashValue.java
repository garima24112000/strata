package io.github.garima24112000.strata.engine;

import java.util.HashMap;
import java.util.Map;

/**
 * A committed hash in memory (ADR-010, section 2): the fields of one generation. The expiry is kept by
 * the entry around it. A {@link Key} as the field's name keeps ADR-003, section 1a's protection against
 * names chosen to collide. Executor thread only.
 */
final class HashValue {
    final long generation;
    private final Map<Key, byte[]> fields;

    HashValue(long generation, int expected) {
        this.generation = generation;
        this.fields = HashMap.newHashMap(expected);
    }

    HashHeader header(long at) {
        return new HashHeader(generation, fields.size(), at);
    }

    byte[] field(Key field) {
        return fields.get(field);
    }

    /** The fields themselves: only read, and only until the next write is applied. */
    Map<Key, byte[]> fields() {
        return fields;
    }

    /**
     * Applies a write of this generation, and checks that the header's count is the number of fields
     * (L-3). Doing it a second time changes nothing.
     */
    void apply(Effect.HashWrite w) {
        for (int i = 0; i < w.fields().length; i++) {
            fields.put(w.fields()[i], w.values()[i]);
        }
        for (Key removed : w.removed()) {
            fields.remove(removed);
        }
        if (fields.size() != w.header().count()) {
            throw new IllegalStateException("after a hash write there are " + fields.size() + " fields but its header says "
                    + w.header().count());
        }
    }
}
