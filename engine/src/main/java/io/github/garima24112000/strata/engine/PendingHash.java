package io.github.garima24112000.strata.engine;

import java.util.HashMap;
import java.util.Map;

/**
 * A hash with pending writes (ADR-010, section 2): the resulting header, and the pending changes of
 * single fields over the committed hash. It never copies the committed fields.
 *
 * <p>A change is a field's latest pending value, or "removed", with the seq of the write that made it; it
 * hides the committed field of the same name. Nothing committed shows through while the write that
 * creates this generation is itself pending: what the key holds then belongs to another generation.
 * Executor thread only.
 */
final class PendingHash {

    /** A field's latest pending change; {@code value} is null when the field is removed. */
    private record Change(long seq, byte[] value) {
    }

    private final long generation;
    private long at;
    private long count;
    /** Whether the committed entry is this generation's, so its fields show through. */
    private boolean overCommitted;
    private final Map<Key, Change> changes = new HashMap<>();

    /** A hash created by the pending write with seq {@code generation}. */
    PendingHash(long generation) {
        this.generation = generation;
    }

    /** The committed hash as it is now, about to get its first pending write. */
    PendingHash(HashHeader committed) {
        this.generation = committed.generation();
        this.count = committed.count();
        this.at = committed.at();
        this.overCommitted = true;
    }

    HashHeader header() {
        return new HashHeader(generation, count, at);
    }

    /** The effect of the pending write {@code seq}: fields set, fields removed, or a new expiry. */
    void apply(long seq, Effect.HashWrite w) {
        for (int i = 0; i < w.fields().length; i++) {
            changes.put(w.fields()[i], new Change(seq, w.values()[i]));
        }
        for (Key removed : w.removed()) {
            changes.put(removed, new Change(seq, null));
        }
        count = w.header().count();
        at = w.header().at();
    }

    /**
     * The write {@code seq} is now in committed state: the changes it made leave, except where a later
     * pending write changed the same field again. The cost is the write's own size.
     */
    void committed(long seq, Effect.HashWrite w) {
        overCommitted = true; // writes commit in seq order, so the one that created the hash came first
        for (Key field : w.fields()) {
            forget(seq, field);
        }
        for (Key field : w.removed()) {
            forget(seq, field);
        }
    }

    private void forget(long seq, Key field) {
        Change c = changes.get(field);
        if (c != null && c.seq() == seq) {
            changes.remove(field);
        }
    }

    /** A field's value, or null if the hash does not have it. */
    byte[] field(Key key, Key field, CommittedStore committed) {
        Change c = changes.get(field);
        if (c != null) {
            return c.value();
        }
        return overCommitted ? committed.field(key, generation, field) : null;
    }

    /** Every field with its value, name then value, in no particular order: references, no copy of either. */
    byte[][] all(Key key, CommittedStore committed) {
        FieldArray out = new FieldArray(count);
        if (overCommitted) {
            committed.fields(key, generation, (field, value) -> {
                if (!changes.containsKey(field)) {
                    out.add(field, value);
                }
            });
        }
        changes.forEach((field, c) -> {
            if (c.value() != null) {
                out.add(field, c.value());
            }
        });
        return out.full();
    }
}
