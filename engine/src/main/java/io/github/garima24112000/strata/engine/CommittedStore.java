package io.github.garima24112000.strata.engine;

import java.util.SplittableRandom;
import java.util.function.BiConsumer;

/**
 * Where committed state lives (ADR-003, section 1; ADR-010, section 9). Section 5 has the in-memory
 * one ({@link CommittedState}); Section 8 puts memtables behind this interface. Every
 * implementation passes {@code CommittedStoreContract}. Executor thread only.
 *
 * <p>A store never consults a clock (ADR-009, E-1): it holds expired entries until it is told to
 * remove them, and {@link #find} returns them. Whether an entry is expired, and whether it may be
 * removed, is the executor's decision.
 */
public interface CommittedStore {

    /**
     * Applies every effect of one record as one step. Records arrive in seq order. Applying a record
     * a second time, before any later one, changes nothing: effects hold results, not changes.
     *
     * @throws IllegalStateException if an effect needs an entry that is not there, or of another type or
     *     generation (ADR-010, L-5): a bug, because ADR-009's removal rule keeps every entry a record
     *     may still need (sections 3a and 7)
     */
    void apply(CommitRecord record);

    /** The entry for {@code key}, expired or not, or null if there is none. */
    Found find(Key key);

    /**
     * Copies the elements at indexes [from, to) of the list {@code key} to {@code out}, from
     * {@code offset}. The arrays are the store's own, never changed (ADR-003, section 1a).
     *
     * @throws IllegalStateException if the key does not hold a list of that generation, or the list
     *     does not hold every index asked for
     */
    void range(Key key, long generation, long from, long to, byte[][] out, int offset);

    /**
     * The value of one field of the hash {@code key}, or null if the hash has no such field. The array
     * is the store's own, never changed.
     *
     * @throws IllegalStateException if the key does not hold a hash of that generation
     */
    byte[] field(Key key, long generation, Key field);

    /**
     * Calls {@code action} for every field of the hash {@code key}, in no particular order.
     *
     * @throws IllegalStateException if the key does not hold a hash of that generation
     */
    void fields(Key key, long generation, BiConsumer<Key, byte[]> action);

    /** Removes the entry for {@code key}: the executor found it expired and removable. */
    void removeExpired(Key key);

    /** The number of entries with an expiry (the volatile set, ADR-009, section 4). */
    int volatileCount();

    /** A random entry of the volatile set, which must not be empty. */
    VolatileKey sample(SplittableRandom random);

    /** The number of entries, expired ones included. */
    int size();

    /** Calls {@code action} for every entry, in no particular order. For {@link StoreView}. */
    void forEach(BiConsumer<Key, Found> action);

    /** A problem with the store's own bookkeeping, as text; empty if there is none. For tests. */
    String check();

    /**
     * What a store holds for a key: a string ({@code value}), a list's header ({@code list}) or a
     * hash's ({@code hash}), the others being null, and the expiry ({@link Expiry#NONE} for none).
     */
    record Found(byte[] value, ListHeader list, HashHeader hash, long at) {
    }

    /** A key with an expiry. */
    interface VolatileKey {
        Key key();

        long at();
    }
}
