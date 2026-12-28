package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.TableEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Puts the tables of a start together, the newest first (ADR-011, section 7, step 4). For each key the first entry found decides. For a
 * list or a hash, older tables only add elements of the same generation that are still missing.
 */
final class TableLoader {
    /** What a key became. */
    private sealed interface Loaded {
    }

    private record StringOrNothing(TableEntry.OfKey entry) implements Loaded {
    }

    private static final class LoadedList implements Loaded {
        private final TableEntry.ListHeader header;
        private final byte[][] elements;
        private int missing;

        private LoadedList(TableEntry.ListHeader header) throws StartRefusedException {
            long length = header.tail() - header.head();
            if (length <= 0 || length > Integer.MAX_VALUE - 8) {
                throw wrong(header, "a list from index " + header.head() + " to " + header.tail());
            }
            this.header = header;
            this.elements = new byte[(int) length][];
            this.missing = elements.length;
        }
    }

    private static final class LoadedHash implements Loaded {
        private final TableEntry.HashHeader header;
        /** Null for a field that was removed. */
        private final Map<Key, byte[]> fields = new HashMap<>();

        private LoadedHash(TableEntry.HashHeader header) {
            this.header = header;
        }
    }

    private final Map<Key, Loaded> keys = new HashMap<>();
    /** The key of the last entry: a key's entries stand together in a table. */
    private Key current;

    /** Takes the next entry of the table that is being read. */
    void entry(TableEntry entry) throws StartRefusedException {
        switch (entry) {
            case TableEntry.OfKey of -> {
                current = Key.of(of.key());
                if (!keys.containsKey(current)) {
                    keys.put(current, switch (of) {
                        case TableEntry.ListHeader h -> new LoadedList(h);
                        case TableEntry.HashHeader h -> new LoadedHash(h);
                        default -> new StringOrNothing(of);
                    });
                }
            }
            case TableEntry.ListElement e -> {
                if (keys.get(current) instanceof LoadedList list && list.header.generation() == e.generation()
                        && e.index() >= list.header.head() && e.index() < list.header.tail()) {
                    int at = (int) (e.index() - list.header.head());
                    if (list.elements[at] == null) { // otherwise a newer table had it (L-6)
                        list.elements[at] = e.element();
                        list.missing--;
                    }
                }
            }
            case TableEntry.OfField f -> {
                if (keys.get(current) instanceof LoadedHash hash && hash.header.generation() == f.generation()) {
                    Key name = Key.of(f.field());
                    if (!hash.fields.containsKey(name)) {
                        hash.fields.put(name, f instanceof TableEntry.HashField set ? set.value() : null);
                    }
                }
            }
        }
    }

    /**
     * Gives everything to an empty store. Expired entries too: the next records may need them (ADR-009, E-1).
     *
     * @throws StartRefusedException if a list has a hole or a hash another number of fields than its header says
     */
    void putInto(CommittedStore store) throws StartRefusedException {
        for (Map.Entry<Key, Loaded> e : keys.entrySet()) {
            Key key = e.getKey();
            switch (e.getValue()) {
                case StringOrNothing s -> {
                    if (s.entry() instanceof TableEntry.StringValue v) {
                        put(store, v.seq(), new Effect.Put(key, v.value(), v.expiry()));
                    }
                }
                case LoadedList list -> {
                    TableEntry.ListHeader h = list.header;
                    if (list.missing > 0) {
                        throw wrong(h, "a list of " + list.elements.length + " elements, and " + list.missing + " are in no table");
                    }
                    put(store, h.generation(), new Effect.ListWrite(key, new ListHeader(h.generation(), h.head(), h.tail(), h.expiry()),
                            h.head(), list.elements));
                }
                case LoadedHash hash -> {
                    TableEntry.HashHeader h = hash.header;
                    List<Key> names = new ArrayList<>();
                    List<byte[]> values = new ArrayList<>();
                    hash.fields.forEach((name, value) -> {
                        if (value != null) {
                            names.add(name);
                            values.add(value);
                        }
                    });
                    if (names.isEmpty() || names.size() != h.fields()) {
                        throw wrong(h, "a hash of " + h.fields() + " fields, and the tables have " + names.size());
                    }
                    put(store, h.generation(), new Effect.HashWrite(key, new HashHeader(h.generation(), h.fields(), h.expiry()),
                            names.toArray(Key[]::new), values.toArray(byte[][]::new), Effect.HashWrite.NO_FIELDS));
                }
            }
        }
        keys.clear();
    }

    /** As the write that made the whole entry at once. The seq is the generation, so a list or a hash is a new one. */
    private static void put(CommittedStore store, long seq, Effect effect) {
        store.apply(new CommitRecord(seq, 0, List.of(effect), 0));
    }

    private static StartRefusedException wrong(TableEntry.OfKey header, String what) {
        return new StartRefusedException("the tables do not fit together: the key " + Key.of(header.key()) + ", written at seq "
                + header.seq() + ", is " + what + ". Nothing was changed.");
    }
}
