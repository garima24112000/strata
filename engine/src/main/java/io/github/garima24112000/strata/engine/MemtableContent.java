package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.TableContent;
import io.github.garima24112000.strata.storage.TableEntry;
import io.github.garima24112000.strata.storage.TableEntryHandler;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A frozen memtable as the entries of a table (ADR-011, section 10). Sorted here, on the background thread that writes the table. */
record MemtableContent(Memtable memtable) implements TableContent {
    private record Element(long seq, byte[] bytes) {
    }

    @Override
    public long minSeq() {
        return memtable.firstSeq();
    }

    @Override
    public long maxSeq() {
        return memtable.lastSeq();
    }

    @Override
    public long timeOfMaxSeq() {
        return memtable.lastTime();
    }

    @Override
    public void writeTo(TableEntryHandler out) throws IOException {
        List<Map.Entry<Key, Memtable.Entry>> sorted = memtable.entries().entrySet().stream()
                .sorted(Comparator.comparing(Map.Entry::getKey)).toList();
        for (Map.Entry<Key, Memtable.Entry> e : sorted) {
            byte[] key = e.getKey().shared();
            Memtable.Entry entry = e.getValue();
            if (droppable(entry)) {
                // Never nothing: an older table may hold an older version of the key.
                out.entry(new TableEntry.Deleted(entry.seq(), key));
                continue;
            }
            switch (entry) {
                case Memtable.StringEntry s -> out.entry(new TableEntry.StringValue(s.seq(), key, s.at(), s.value()));
                case Memtable.DeletedEntry d -> out.entry(new TableEntry.Deleted(d.seq(), key));
                case Memtable.ListEntry list -> writeList(key, list, out);
                case Memtable.HashEntry hash -> writeHash(key, hash, out);
            }
        }
    }

    /** ADR-009, E-5: the entry has expired, and no record behind this memtable may still need it. */
    private boolean droppable(Memtable.Entry entry) {
        return !Expiry.live(at(entry), memtable.expiryTime());
    }

    private static long at(Memtable.Entry entry) {
        return switch (entry) {
            case Memtable.StringEntry s -> s.at();
            case Memtable.DeletedEntry d -> Expiry.NONE;
            case Memtable.ListEntry list -> list.header().at();
            case Memtable.HashEntry hash -> hash.header().at();
        };
    }

    private static void writeList(byte[] key, Memtable.ListEntry list, TableEntryHandler out) throws IOException {
        ListHeader h = list.header();
        out.entry(new TableEntry.ListHeader(list.seq(), key, h.generation(), h.head(), h.tail(), h.at()));
        TreeMap<Long, Element> elements = new TreeMap<>();
        for (Memtable.Run run = list.newest(); run != null; run = run.older()) {
            for (int i = 0; i < run.elements().length; i++) {
                long index = run.first() + i;
                if (index >= h.head() && index < h.tail()) {
                    elements.putIfAbsent(index, new Element(run.seq(), run.elements()[i])); // the newest run comes first (L-7)
                }
            }
        }
        for (Map.Entry<Long, Element> e : elements.entrySet()) {
            out.entry(new TableEntry.ListElement(e.getValue().seq(), key, h.generation(), e.getKey(), e.getValue().bytes()));
        }
    }

    private static void writeHash(byte[] key, Memtable.HashEntry hash, TableEntryHandler out) throws IOException {
        HashHeader h = hash.header();
        out.entry(new TableEntry.HashHeader(hash.seq(), key, h.generation(), h.count(), h.at()));
        for (Map.Entry<Key, Memtable.Field> e : new TreeMap<>(hash.fields()).entrySet()) {
            byte[] field = e.getKey().shared();
            Memtable.Field f = e.getValue();
            out.entry(f.value() == null ? new TableEntry.RemovedField(f.seq(), key, h.generation(), field)
                    : new TableEntry.HashField(f.seq(), key, h.generation(), field, f.value()));
        }
    }
}
