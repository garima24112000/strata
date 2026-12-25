package io.github.garima24112000.strata.storage;

import java.util.Arrays;

/**
 * Checks the order of a table's entries, when it is written and when it is read (ADR-011, section 3): by key, bytes unsigned;
 * for one key first its one entry of the key itself, then its elements by signed index or its fields by name.
 */
final class TableOrder {
    private final long minSeq;
    private final long maxSeq;
    private TableEntry.OfKey current;
    /** The last element or field of {@link #current}, or null. */
    private TableEntry.OfElement last;

    TableOrder(long minSeq, long maxSeq) {
        this.minSeq = minSeq;
        this.maxSeq = maxSeq;
    }

    /** Takes the next entry. Returns null if it may stand here, otherwise what is wrong with it. */
    String next(TableEntry entry) {
        if (entry.seq() < minSeq || entry.seq() > maxSeq) {
            return "seq " + entry.seq() + " is outside the table's range " + minSeq + " to " + maxSeq;
        }
        return switch (entry) {
            case TableEntry.OfKey key -> nextKey(key);
            case TableEntry.OfElement element -> nextElement(element);
        };
    }

    private String nextKey(TableEntry.OfKey key) {
        if (current != null && Arrays.compareUnsigned(current.key(), key.key()) >= 0) {
            return "a key is not greater than the one before it";
        }
        current = key;
        last = null;
        return null;
    }

    private String nextElement(TableEntry.OfElement element) {
        if (current == null || !Arrays.equals(current.key(), element.key())) {
            return "an element without a header in front of it";
        }
        boolean fits = switch (element) {
            case TableEntry.ListElement e -> current instanceof TableEntry.ListHeader header
                    && header.generation() == e.generation() && e.index() >= header.head() && e.index() < header.tail();
            case TableEntry.OfField f -> current instanceof TableEntry.HashHeader header
                    && header.generation() == f.generation();
        };
        if (!fits) {
            return "an element that does not belong to the header in front of it";
        }
        if (last != null && !isAfterLast(element)) {
            return "an element is not greater than the one before it";
        }
        last = element;
        return null;
    }

    private boolean isAfterLast(TableEntry.OfElement element) {
        return switch (element) {
            case TableEntry.ListElement e -> e.index() > ((TableEntry.ListElement) last).index();
            case TableEntry.OfField f -> Arrays.compareUnsigned(f.field(), ((TableEntry.OfField) last).field()) > 0;
        };
    }
}
