package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;

/**
 * One entry of a table: the newest state of a key, of a list element or of a hash field in the range of seqs that the table
 * covers (ADR-011, section 3). The arrays are shared, never changed. {@code expiry} is {@link Long#MIN_VALUE} for none.
 */
public sealed interface TableEntry {
    byte kind();

    /** The seq of the write that made it. */
    long seq();

    byte[] key();

    /** Writes what follows the kind, the seq and the key. */
    void writeRest(TableOutput out) throws IOException;

    /** Writes what the index repeats of the entry besides kind and key: the generation and the index or field, if any. */
    default void writePlace(TableOutput out) throws IOException {
    }

    /** How many bytes {@link #writeRest} writes. */
    long restBytes();

    /** The first entry of a key. Exactly one of these stands in front of a key's elements or fields. */
    sealed interface OfKey extends TableEntry {
    }

    /** An element of a list or a field of a hash. It belongs to the header with the same generation in front of it. */
    sealed interface OfElement extends TableEntry {
        long generation();
    }

    /** A field of a hash, with its value or removed. */
    sealed interface OfField extends OfElement {
        byte[] field();
    }

    record StringValue(long seq, byte[] key, long expiry, byte[] value) implements OfKey {
        @Override
        public byte kind() {
            return TableFormat.STRING;
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            out.putLong(expiry);
            out.putBytes(value);
        }

        @Override
        public long restBytes() {
            return Long.BYTES + Integer.BYTES + (long) value.length;
        }
    }

    /** The key does not exist, whatever older tables say. */
    record Deleted(long seq, byte[] key) implements OfKey {
        @Override
        public byte kind() {
            return TableFormat.DELETED;
        }

        @Override
        public void writeRest(TableOutput out) {
        }

        @Override
        public long restBytes() {
            return 0;
        }
    }

    /** A list whose elements have the indexes from {@code head} up to {@code tail}, without {@code tail}. */
    record ListHeader(long seq, byte[] key, long generation, long head, long tail, long expiry) implements OfKey {
        @Override
        public byte kind() {
            return TableFormat.LIST_HEADER;
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            out.putLong(generation);
            out.putLong(head);
            out.putLong(tail);
            out.putLong(expiry);
        }

        @Override
        public long restBytes() {
            return 4 * Long.BYTES;
        }
    }

    record HashHeader(long seq, byte[] key, long generation, long fields, long expiry) implements OfKey {
        @Override
        public byte kind() {
            return TableFormat.HASH_HEADER;
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            out.putLong(generation);
            out.putLong(fields);
            out.putLong(expiry);
        }

        @Override
        public long restBytes() {
            return 3 * Long.BYTES;
        }
    }

    record ListElement(long seq, byte[] key, long generation, long index, byte[] element) implements OfElement {
        @Override
        public byte kind() {
            return TableFormat.LIST_ELEMENT;
        }

        @Override
        public void writePlace(TableOutput out) throws IOException {
            out.putLong(generation);
            out.putLong(index);
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            writePlace(out);
            out.putBytes(element);
        }

        @Override
        public long restBytes() {
            return 2 * Long.BYTES + Integer.BYTES + (long) element.length;
        }
    }

    record HashField(long seq, byte[] key, long generation, byte[] field, byte[] value) implements OfField {
        @Override
        public byte kind() {
            return TableFormat.HASH_FIELD;
        }

        @Override
        public void writePlace(TableOutput out) throws IOException {
            out.putLong(generation);
            out.putBytes(field);
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            writePlace(out);
            out.putBytes(value);
        }

        @Override
        public long restBytes() {
            return Long.BYTES + 2 * Integer.BYTES + (long) field.length + value.length;
        }
    }

    /** The field does not exist, whatever older tables say. */
    record RemovedField(long seq, byte[] key, long generation, byte[] field) implements OfField {
        @Override
        public byte kind() {
            return TableFormat.REMOVED_FIELD;
        }

        @Override
        public void writePlace(TableOutput out) throws IOException {
            out.putLong(generation);
            out.putBytes(field);
        }

        @Override
        public void writeRest(TableOutput out) throws IOException {
            writePlace(out);
        }

        @Override
        public long restBytes() {
            return Long.BYTES + Integer.BYTES + (long) field.length;
        }
    }

    /** All bytes of the entry in the file. */
    default long bytes() {
        return Byte.BYTES + Long.BYTES + Integer.BYTES + key().length + restBytes();
    }

    default void write(TableOutput out) throws IOException {
        out.putByte(kind());
        out.putLong(seq());
        out.putBytes(key());
        writeRest(out);
    }

    /**
     * Reads the entry at the position of {@code in}.
     *
     * @return null if its kind is unknown
     * @throws BufferUnderflowException if it does not end inside {@code in}
     */
    static TableEntry read(ByteBuffer in) {
        byte kind = in.get();
        if (kind < TableFormat.STRING || kind > TableFormat.REMOVED_FIELD) {
            return null;
        }
        long seq = in.getLong();
        byte[] key = TableFormat.readBytes(in);
        return switch (kind) {
            case TableFormat.STRING -> new StringValue(seq, key, in.getLong(), TableFormat.readBytes(in));
            case TableFormat.DELETED -> new Deleted(seq, key);
            case TableFormat.LIST_HEADER ->
                    new ListHeader(seq, key, in.getLong(), in.getLong(), in.getLong(), in.getLong());
            case TableFormat.HASH_HEADER -> new HashHeader(seq, key, in.getLong(), in.getLong(), in.getLong());
            case TableFormat.LIST_ELEMENT ->
                    new ListElement(seq, key, in.getLong(), in.getLong(), TableFormat.readBytes(in));
            case TableFormat.HASH_FIELD ->
                    new HashField(seq, key, in.getLong(), TableFormat.readBytes(in), TableFormat.readBytes(in));
            default -> new RemovedField(seq, key, in.getLong(), TableFormat.readBytes(in));
        };
    }
}
