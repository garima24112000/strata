package io.github.garima24112000.strata.engine;

import java.util.Arrays;
import java.util.HashMap;
import java.util.SplittableRandom;
import java.util.function.BiConsumer;

/**
 * Committed state in memory (ADR-003, section 1; the {@link CommittedStore} of Section 5) with expiry (ADR-009, section 4): a map from key to either
 * the value (a {@code byte[]}, a {@link ListValue} or a {@link HashValue}, no expiry) or an {@link ExpiringValue} around it, plus the volatile set: an array of the
 * expiring entries, sampled at random by active expiry. Executor thread only.
 *
 * <p>{@link #apply} never consults a clock (invariant E-1); removing expired entries is the
 * executor's decision ({@link #removeExpired}), under ADR-009's removal rule.
 */
final class CommittedState implements CommittedStore {
    private final HashMap<Key, Object> map = new HashMap<>();
    private ExpiringValue[] volatileSet = new ExpiringValue[16];
    private int volatileCount;

    /** The stored entry: a {@code byte[]}, a {@link ListValue}, a {@link HashValue}, an {@link ExpiringValue}, or null. */
    Object raw(Key key) {
        return map.get(key);
    }

    /** The entry's string. */
    static byte[] value(Object raw) {
        return (byte[]) unwrapped(raw);
    }

    /** The entry without its expiry: a {@code byte[]}, a {@link ListValue}, a {@link HashValue}, or null. */
    private static Object unwrapped(Object raw) {
        return raw instanceof ExpiringValue e ? e.value : raw;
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
        long at = at(raw);
        return switch (unwrapped(raw)) {
            case ListValue list -> new Found(null, list.header(at), null, at);
            case HashValue hash -> new Found(null, null, hash.header(at), at);
            default -> new Found(value(raw), null, null, at);
        };
    }

    @Override
    public void range(Key key, long generation, long from, long to, byte[][] out, int offset) {
        if (!(unwrapped(map.get(key)) instanceof ListValue list) || list.generation != generation) {
            throw new IllegalStateException("no committed list of generation " + generation + " at " + key);
        }
        list.copy(from, to, out, offset);
    }

    private HashValue hash(Key key, long generation) {
        if (!(unwrapped(map.get(key)) instanceof HashValue hash) || hash.generation != generation) {
            throw new IllegalStateException("no committed hash of generation " + generation + " at " + key);
        }
        return hash;
    }

    @Override
    public byte[] field(Key key, long generation, Key field) {
        return hash(key, generation).field(field);
    }

    @Override
    public void fields(Key key, long generation, BiConsumer<Key, byte[]> action) {
        hash(key, generation).fields().forEach(action);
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
            apply(record.seq(), e);
        }
    }

    /**
     * Applies one effect of a committed write. An {@link Effect.Expire} for a key with no string, or a
     * {@link Effect.ListWrite} or {@link Effect.HashWrite} for a generation that is neither the entry's nor its own seq, is a bug
     * (ADR-009, E-1 and section 3a; ADR-010, L-5): it throws, which stops the executor.
     */
    void apply(long seq, Effect effect) {
        switch (effect) {
            case Effect.Put p -> put(p.key(), p.value(), p.at());
            case Effect.Delete d -> dropVolatile(map.remove(d.key()));
            case Effect.Expire x -> {
                Object raw = map.get(x.key());
                if (raw == null) {
                    throw new IllegalStateException("an Expire effect for " + x.key()
                            + " found no committed entry: an expired entry was removed while a record still needed it");
                }
                if (!(unwrapped(raw) instanceof byte[])) {
                    throw new IllegalStateException("an Expire effect for " + x.key()
                            + " found a list or a hash, whose expiry is in its header");
                }
                put(x.key(), value(raw), x.at());
            }
            case Effect.ListWrite w -> {
                long generation = w.header().generation();
                ListValue list;
                if (generation == seq) {
                    list = new ListValue(generation, w.first(), w.elements().length); // replaces whatever is there
                } else if (unwrapped(map.get(w.key())) instanceof ListValue l && l.generation == generation) {
                    list = l;
                } else {
                    throw new IllegalStateException("a list write of generation " + generation + " with seq " + seq + " for "
                            + w.key() + " found no committed list of that generation");
                }
                list.apply(w);
                putIfChanged(w.key(), list, w.header().at());
            }
            case Effect.HashWrite w -> {
                long generation = w.header().generation();
                HashValue hash;
                if (generation == seq) {
                    hash = new HashValue(generation, w.fields().length); // replaces whatever is there
                } else if (unwrapped(map.get(w.key())) instanceof HashValue h && h.generation == generation) {
                    hash = h;
                } else {
                    throw new IllegalStateException("a hash write of generation " + generation + " with seq " + seq + " for "
                            + w.key() + " found no committed hash of that generation");
                }
                hash.apply(w);
                putIfChanged(w.key(), hash, w.header().at());
            }
        }
    }

    /** Puts a list or hash changed in place, unless the entry already holds it with this expiry. */
    private void putIfChanged(Key key, Object value, long at) {
        Object raw = map.get(key);
        if (unwrapped(raw) != value || at(raw) != at) {
            put(key, value, at);
        }
    }

    private void put(Key key, Object value, long at) {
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
