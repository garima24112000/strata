package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.LogRecord;
import io.github.garima24112000.strata.storage.RecordOutput;
import io.github.garima24112000.strata.storage.StartRefusedException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Effects as bytes of a log record, and back (ADR-004, section 1, "Effects"). */
final class EffectCodec {
    private static final byte PUT = 1;
    private static final byte DELETE = 2;
    private static final byte EXPIRE = 3;
    private static final byte LIST_WRITE = 4;
    private static final byte HASH_WRITE = 5;

    private static final int KIND = Byte.BYTES;
    private static final int LENGTH = Integer.BYTES;

    private EffectCodec() {
    }

    /** {@code record} as the log writes it: all its effects in one log record, so they are there together or not at all. */
    static LogRecord toLog(CommitRecord record) {
        long size = 0;
        for (Effect effect : record.effects()) {
            size += size(effect);
        }
        return new Encoded(record, Math.toIntExact(size));
    }

    private record Encoded(CommitRecord record, int effectBytes) implements LogRecord {
        @Override
        public long seq() {
            return record.seq();
        }

        @Override
        public long time() {
            return record.time();
        }

        @Override
        public int count() {
            return record.effects().size();
        }

        @Override
        public void writeEffects(RecordOutput out) throws IOException {
            for (Effect effect : record.effects()) {
                write(effect, out);
            }
        }
    }

    private static long size(Effect effect) {
        long key = KIND + LENGTH + (long) effect.key().length();
        return key + switch (effect) {
            case Effect.Put p -> Long.BYTES + LENGTH + (long) p.value().length;
            case Effect.Delete d -> 0;
            case Effect.Expire x -> Long.BYTES;
            case Effect.ListWrite w -> {
                long bytes = 5 * Long.BYTES + LENGTH;
                for (byte[] element : w.elements()) {
                    bytes += LENGTH + (long) element.length;
                }
                yield bytes;
            }
            case Effect.HashWrite w -> {
                long bytes = 3 * Long.BYTES + 2 * LENGTH;
                for (int i = 0; i < w.fields().length; i++) {
                    bytes += 2 * LENGTH + w.fields()[i].length() + (long) w.values()[i].length;
                }
                for (Key field : w.removed()) {
                    bytes += LENGTH + (long) field.length();
                }
                yield bytes;
            }
        };
    }

    private static void write(Effect effect, RecordOutput out) throws IOException {
        switch (effect) {
            case Effect.Put p -> {
                start(PUT, p, out);
                out.putLong(p.at());
                bytes(p.value(), out);
            }
            case Effect.Delete d -> start(DELETE, d, out);
            case Effect.Expire x -> {
                start(EXPIRE, x, out);
                out.putLong(x.at());
            }
            case Effect.ListWrite w -> {
                start(LIST_WRITE, w, out);
                out.putLong(w.header().generation());
                out.putLong(w.header().head());
                out.putLong(w.header().tail());
                out.putLong(w.header().at());
                out.putLong(w.first());
                out.putInt(w.elements().length);
                for (byte[] element : w.elements()) {
                    bytes(element, out);
                }
            }
            case Effect.HashWrite w -> {
                start(HASH_WRITE, w, out);
                out.putLong(w.header().generation());
                out.putLong(w.header().count());
                out.putLong(w.header().at());
                out.putInt(w.fields().length);
                for (int i = 0; i < w.fields().length; i++) {
                    bytes(w.fields()[i].shared(), out);
                    bytes(w.values()[i], out);
                }
                out.putInt(w.removed().length);
                for (Key field : w.removed()) {
                    bytes(field.shared(), out);
                }
            }
        }
    }

    private static void start(byte kind, Effect effect, RecordOutput out) throws IOException {
        out.putByte(kind);
        bytes(effect.key().shared(), out);
    }

    private static void bytes(byte[] value, RecordOutput out) throws IOException {
        out.putInt(value.length);
        out.putBytes(value);
    }

    /**
     * The effects of the record {@code seq}. The bytes are copied, so {@code in} may be used again.
     *
     * @throws StartRefusedException if they are not {@code count} effects this server knows. The record's checksum was
     *     right, so it was written like this: by a newer server, or by a bug. It is never skipped
     */
    static List<Effect> read(long seq, int count, ByteBuffer in) throws StartRefusedException {
        try {
            List<Effect> effects = new ArrayList<>(Math.min(count, in.remaining()));
            for (int i = 0; i < count; i++) {
                effects.add(readEffect(in));
            }
            if (in.hasRemaining()) {
                throw new IllegalArgumentException(in.remaining() + " bytes are left over");
            }
            return effects;
        } catch (IllegalArgumentException | java.nio.BufferUnderflowException e) {
            String reason = e.getMessage() == null ? "it ends too early" : e.getMessage();
            throw new StartRefusedException("the log record of seq " + seq + " cannot be understood: " + reason
                    + ". It is not skipped, because that would lose a write. Nothing was changed.");
        }
    }

    private static Effect readEffect(ByteBuffer in) {
        byte kind = in.get();
        if (kind < PUT || kind > HASH_WRITE) {
            throw new IllegalArgumentException("it has an effect of the unknown kind " + kind);
        }
        Key key = Key.of(readBytes(in));
        return switch (kind) {
            case PUT -> {
                long at = in.getLong();
                yield new Effect.Put(key, readBytes(in), at);
            }
            case DELETE -> new Effect.Delete(key);
            case EXPIRE -> new Effect.Expire(key, in.getLong());
            case LIST_WRITE -> {
                ListHeader header = new ListHeader(in.getLong(), in.getLong(), in.getLong(), in.getLong());
                long first = in.getLong();
                byte[][] elements = new byte[readCount(in, LENGTH)][];
                for (int i = 0; i < elements.length; i++) {
                    elements[i] = readBytes(in);
                }
                yield new Effect.ListWrite(key, header, first, elements);
            }
            default -> {
                HashHeader header = new HashHeader(in.getLong(), in.getLong(), in.getLong());
                Key[] fields = new Key[readCount(in, 2 * LENGTH)];
                byte[][] values = new byte[fields.length][];
                for (int i = 0; i < fields.length; i++) {
                    fields[i] = Key.of(readBytes(in));
                    values[i] = readBytes(in);
                }
                Key[] removed = new Key[readCount(in, LENGTH)];
                for (int i = 0; i < removed.length; i++) {
                    removed[i] = Key.of(readBytes(in));
                }
                yield new Effect.HashWrite(key, header, fields, values, removed);
            }
        };
    }

    /** A count of things that take at least {@code least} bytes each: checked before an array is made for them. */
    private static int readCount(ByteBuffer in, int least) {
        int count = in.getInt();
        if (count < 0 || count > in.remaining() / least) {
            throw new IllegalArgumentException("it says it has " + count + " parts in " + in.remaining() + " bytes");
        }
        return count;
    }

    private static byte[] readBytes(ByteBuffer in) {
        byte[] value = new byte[readCount(in, 1)];
        in.get(value);
        return value;
    }
}
