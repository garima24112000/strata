package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.LogWriter;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The changes of one unbroken range of committed seqs, kept to be written into one table (ADR-011, sections 1 and 10). It has one
 * entry for each key that changed, with the seq of the newest change; for a list or a hash only the elements and fields that changed.
 * Arrays are shared with the records and the in-memory map, never copied (ADR-003, section 1a).
 *
 * <p>Changed only by the executor thread, and not at all once it is frozen.
 */
final class Memtable {
    /** What a key became. */
    sealed interface Entry {
        /** The seq of the last write that changed the key. */
        long seq();

        /** The charge besides {@link MemtableCharge#PER_KEY} and the key's bytes. */
        long charge();
    }

    /** A string: its value and expiry together, also if the write was an {@code EXPIRE}. */
    record StringEntry(long seq, byte[] value, long at) implements Entry {
        @Override
        public long charge() {
            return value.length;
        }
    }

    /** The key was removed. An older table may still hold it, so this is an entry of its own. */
    record DeletedEntry(long seq) implements Entry {
        @Override
        public long charge() {
            return 0;
        }
    }

    /** The elements of one push, at the indexes from {@code first} up, and the push before it. */
    record Run(long seq, long first, byte[][] elements, Run older) {
    }

    /** A list: its newest header, and one run for each push of this generation, the newest first. */
    static final class ListEntry implements Entry {
        private long seq;
        private ListHeader header;
        private Run newest;
        private long charge = MemtableCharge.PER_COLLECTION;

        /** Returns by how much the charge grew. */
        private long apply(long writeSeq, Effect.ListWrite w) {
            seq = writeSeq;
            header = w.header();
            if (w.elements().length == 0) {
                return 0;
            }
            newest = new Run(writeSeq, w.first(), w.elements(), newest);
            long added = MemtableCharge.PER_RUN;
            for (byte[] element : w.elements()) {
                added += MemtableCharge.PER_ELEMENT + element.length;
            }
            charge += added;
            return added;
        }

        @Override
        public long seq() {
            return seq;
        }

        @Override
        public long charge() {
            return charge;
        }

        ListHeader header() {
            return header;
        }

        /** The last push, or null if this memtable has only a new header. Where runs overlap, the newest one counts (L-6). */
        Run newest() {
            return newest;
        }
    }

    /** What a hash field became: its value, or null if it was removed. */
    record Field(long seq, byte[] value) {
    }

    /** A hash: its newest header, and the newest state of each field of this generation that changed. */
    static final class HashEntry implements Entry {
        private long seq;
        private HashHeader header;
        private final Map<Key, Field> fields;
        private long charge = MemtableCharge.PER_COLLECTION;

        private HashEntry(int expected) {
            this.fields = HashMap.newHashMap(expected);
        }

        /** Returns by how much the charge grew. */
        private long apply(long writeSeq, Effect.HashWrite w) {
            seq = writeSeq;
            header = w.header();
            long added = 0;
            for (int i = 0; i < w.fields().length; i++) {
                added += put(w.fields()[i], new Field(writeSeq, w.values()[i]));
            }
            for (Key removed : w.removed()) {
                added += put(removed, new Field(writeSeq, null)); // an older table may hold the field
            }
            charge += added;
            return added;
        }

        private long put(Key name, Field field) {
            Field old = fields.put(name, field);
            return valueBytes(field) + (old == null ? MemtableCharge.PER_FIELD + name.length() : -valueBytes(old));
        }

        private static long valueBytes(Field field) {
            return field.value() == null ? 0 : field.value().length;
        }

        @Override
        public long seq() {
            return seq;
        }

        @Override
        public long charge() {
            return charge;
        }

        HashHeader header() {
            return header;
        }

        Map<Key, Field> fields() {
            return Collections.unmodifiableMap(fields);
        }
    }

    private final long firstSeq;
    private long lastSeq;
    private long lastTime;
    private long expiryTime;
    private final HashMap<Key, Entry> entries = new HashMap<>();
    private long charge;
    private long logBytes;

    /** An empty memtable that begins with the record {@code firstSeq}. */
    Memtable(long firstSeq) {
        this.firstSeq = firstSeq;
        this.lastSeq = firstSeq - 1;
    }

    /**
     * Adds the changes of a committed record.
     *
     * @param committed the in-memory map with the record already applied, which has checked that it fits
     */
    void apply(CommitRecord record, CommittedStore committed) {
        long seq = record.seq();
        if (seq != lastSeq + 1) {
            throw new IllegalStateException("a memtable that ends at seq " + lastSeq + " got the record of seq " + seq);
        }
        for (Effect effect : record.effects()) {
            switch (effect) {
                case Effect.Put p -> put(p.key(), new StringEntry(seq, p.value(), p.at()));
                case Effect.Delete d -> put(d.key(), new DeletedEntry(seq));
                // The value may be in an older table only: the entry must not need it (ADR-011, section 3).
                case Effect.Expire x -> put(x.key(), new StringEntry(seq, committed.find(x.key()).value(), x.at()));
                case Effect.ListWrite w -> {
                    ListEntry list;
                    if (entries.get(w.key()) instanceof ListEntry e && e.header.generation() == w.header().generation()) {
                        list = e;
                    } else {
                        list = new ListEntry();
                        put(w.key(), list); // replaces an older generation or another type, whose elements no longer count
                    }
                    charge += list.apply(seq, w);
                }
                case Effect.HashWrite w -> {
                    HashEntry hash;
                    if (entries.get(w.key()) instanceof HashEntry e && e.header.generation() == w.header().generation()) {
                        hash = e;
                    } else {
                        hash = new HashEntry(w.fields().length + w.removed().length);
                        put(w.key(), hash); // replaces an older generation or another type, whose elements no longer count
                    }
                    charge += hash.apply(seq, w);
                }
            }
        }
        lastSeq = seq;
        lastTime = record.time();
        logBytes += LogWriter.bytesOf(EffectCodec.toLog(record));
    }

    private void put(Key key, Entry entry) {
        Entry old = entries.put(key, entry);
        charge += entry.charge() + (old == null ? MemtableCharge.PER_KEY + key.length() : -old.charge());
    }

    boolean isEmpty() {
        return lastSeq < firstSeq;
    }

    long firstSeq() {
        return firstSeq;
    }

    /** The last seq in it; the one before {@link #firstSeq} if it is empty. */
    long lastSeq() {
        return lastSeq;
    }

    /** The time of the record at {@link #lastSeq}. */
    long lastTime() {
        return lastTime;
    }

    /**
     * It no longer changes.
     *
     * @param expiryTime no record behind this memtable has a lower time
     */
    void freeze(long expiryTime) {
        this.expiryTime = expiryTime;
    }

    /** Set when it was frozen. An entry that had expired by then may leave the memtable as a delete marker (ADR-009, E-5). */
    long expiryTime() {
        return expiryTime;
    }

    /** What the entries are charged ({@link MemtableCharge}). */
    long charge() {
        return charge;
    }

    /** What its records take in the log. */
    long logBytes() {
        return logBytes;
    }

    Map<Key, Entry> entries() {
        return Collections.unmodifiableMap(entries);
    }
}
