package io.github.garima24112000.strata.engine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.SplittableRandom;
import java.util.function.BiConsumer;

/**
 * Committed state in memory (ADR-003, section 1; the {@link CommittedStore} of Section 5) with expiry (ADR-009, section 4): a map from key to either
 * the value array (no expiry) or an {@link ExpiringValue}, plus the volatile set: an array of the
 * expiring entries, sampled at random by active expiry. Executor thread only.
 *
 * <p>{@link #apply} never consults a clock (invariant E-1); removing expired entries is the
 * executor's decision ({@link #removeExpired}), under ADR-009's removal rule.
 */
final class CommittedState implements CommittedStore {
    private final HashMap<Key, Object> map = new HashMap<>();
    private ExpiringValue[] volatileSet = new ExpiringValue[16];
    private int volatileCount;

    /** The stored entry: a {@code byte[]}, an {@link ExpiringValue}, or null. */
    Object raw(Key key) {
        return map.get(key);
    }

    static byte[] value(Object raw) {
        return raw instanceof ExpiringValue e ? e.value : (byte[]) raw;
    }

    static long at(Object raw) {
        return raw instanceof ExpiringValue e ? e.at : Expiry.NONE;
    }

    @Override
    public Found find(Key key) {
        Object raw = map.get(key);
        return raw == null ? null : found(raw);
    }

    private static Found found(Object raw) {
        return new Found(value(raw), at(raw));
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public int volatileCount() {
        return volatileCount;
    }

    @Override
    public void apply(CommitRecord record) {
        for (Effect e : record.effects()) {
            apply(e);
        }
    }

    /**
     * Applies one effect of a committed write. An {@link Effect.Expire} for a key with no entry is a
     * bug (ADR-009, E-1 and section 3a): it throws, which stops the executor.
     */
    void apply(Effect effect) {
        switch (effect) {
            case Effect.Put p -> put(p.key(), p.value(), p.at());
            case Effect.Delete d -> dropVolatile(map.remove(d.key()));
            case Effect.Expire x -> {
                Object raw = map.get(x.key());
                if (raw == null) {
                    throw new IllegalStateException("an Expire effect for " + x.key()
                            + " found no committed entry: an expired entry was removed while a record still needed it");
                }
                put(x.key(), value(raw), x.at());
            }
        }
    }

    private void put(Key key, byte[] value, long at) {
        if (at == Expiry.NONE) {
            dropVolatile(map.put(key, value));
        } else {
            ExpiringValue e = new ExpiringValue(value, at, key);
            dropVolatile(map.put(key, e));
            addVolatile(e);
        }
    }

    @Override
    public void removeExpired(Key key) {
        dropVolatile(map.remove(key));
    }

    @Override
    public VolatileKey sample(SplittableRandom random) {
        return volatileSet[random.nextInt(volatileCount)];
    }

    private void addVolatile(ExpiringValue e) {
        if (volatileCount == volatileSet.length) {
            volatileSet = Arrays.copyOf(volatileSet, volatileCount * 2);
        }
        e.slot = volatileCount;
        volatileSet[volatileCount++] = e;
    }

    private void dropVolatile(Object raw) {
        if (raw instanceof ExpiringValue e && e.slot >= 0) {
            ExpiringValue last = volatileSet[--volatileCount];
            volatileSet[e.slot] = last;
            last.slot = e.slot;
            volatileSet[volatileCount] = null;
            e.slot = -1;
        }
    }

    @Override
    public void forEach(BiConsumer<Key, Found> action) {
        map.forEach((k, raw) -> action.accept(k, found(raw)));
    }

    @Override
    public String check() {
        return checkVolatileSet();
    }

    /** Problems with the volatile set's bookkeeping, as text; empty if none. */
    String checkVolatileSet() {
        int expiring = 0;
        for (Object raw : map.values()) {
            if (raw instanceof ExpiringValue e) {
                expiring++;
                if (e.slot < 0 || e.slot >= volatileCount || volatileSet[e.slot] != e) {
                    return "the expiring entry for " + e.key + " is not at its slot in the volatile set";
                }
            }
        }
        return expiring == volatileCount ? "" : volatileCount + " entries in the volatile set for " + expiring + " expiring keys";
    }
}
