package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32C;

/** Records, and logs made of them, for the tests of this module. */
final class TestLog {
    /** Small files and buffers, so that a few records reach every edge. */
    static final LogSettings SMALL = new LogSettings(1000, 1024);
    /** The size of a file's header, by the table of ADR-004. */
    static final int HEADER = 72;

    private TestLog() {
    }

    /** A record whose effects are any bytes. */
    static final class Rec implements LogRecord {
        private final long seq;
        private final long time;
        private final int count;
        private final byte[] effects;

        Rec(long seq, long time, int count, byte[] effects) {
            this.seq = seq;
            this.time = time;
            this.count = count;
            this.effects = effects;
        }

        /** The record of this seq with {@code size} effect bytes, always the same ones. */
        static Rec of(long seq, int size) {
            byte[] effects = new byte[size];
            for (int i = 0; i < size; i++) {
                effects[i] = (byte) (seq * 31 + i * 7 + (i >> 8));
            }
            return new Rec(seq, 1000 + seq, 1, effects);
        }

        @Override
        public long seq() {
            return seq;
        }

        @Override
        public long time() {
            return time;
        }

        @Override
        public int count() {
            return count;
        }

        @Override
        public int effectBytes() {
            return effects.length;
        }

        @Override
        public void writeEffects(RecordOutput out) throws IOException {
            out.putBytes(effects);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Rec that && seq == that.seq && time == that.time && count == that.count
                    && Arrays.equals(effects, that.effects);
        }

        @Override
        public int hashCode() {
            return Objects.hash(seq, time, count, Arrays.hashCode(effects));
        }

        @Override
        public String toString() {
            return "seq " + seq + " time " + time + " count " + count + " (" + effects.length + " bytes)";
        }
    }

    /** What one start found, and the log it can go on with. */
    record Started(OpenedLog log, List<Rec> records) {
        LogWriter writer() {
            return log.writer();
        }

        void append(int size, int count) throws IOException {
            long seq = log.writer().written().seq();
            for (int i = 1; i <= count; i++) {
                log.writer().append(Rec.of(seq + i, size));
            }
            log.writer().flush();
        }
    }

    static Started start(Directory disk, LogSettings settings) throws IOException {
        List<Rec> records = new ArrayList<>();
        OpenedLog log = WriteAheadLog.open(disk, settings, (seq, time, count, effects) -> {
            byte[] bytes = new byte[effects.remaining()];
            effects.get(bytes);
            records.add(new Rec(seq, time, count, bytes));
        });
        return new Started(log, records);
    }

    static Started start(Directory disk) throws IOException {
        return start(disk, SMALL);
    }

    /** The records 1 to {@code count}, as {@link Started#append} writes them. */
    static List<Rec> records(int size, int count) {
        List<Rec> all = new ArrayList<>();
        for (int seq = 1; seq <= count; seq++) {
            all.add(Rec.of(seq, size));
        }
        return all;
    }

    static List<String> logFiles(Directory disk) throws IOException {
        return disk.list().stream().filter(LogFormat::isLogName).toList();
    }

    static String lastFile(Directory disk) throws IOException {
        return logFiles(disk).getLast();
    }

    /** The log id and the secret in a file's header. */
    static LogIdentity identityOf(byte[] file) {
        ByteBuffer header = ByteBuffer.wrap(file);
        return new LogIdentity(header.getLong(32), Long.reverseBytes(header.getLong(40)), Long.reverseBytes(header.getLong(48)));
    }

    /** The value in a file's header that is its own. */
    static long fileValueOf(byte[] file) {
        return ByteBuffer.wrap(file).getLong(56);
    }

    /** The header of a file, taken apart by hand. */
    static SegmentHeader headerOf(byte[] file) {
        ByteBuffer header = ByteBuffer.wrap(file);
        return new SegmentHeader(header.getLong(16), header.getLong(24), identityOf(file), fileValueOf(file));
    }

    /** A record of the file with the header {@code file}, put together by hand from the tables of ADR-004. */
    static byte[] raw(SegmentHeader file, int type, long seq, long time, long synced, int count, byte[] effects) {
        LogIdentity log = file.log();
        ByteBuffer out = ByteBuffer.allocate(4 + 29 + effects.length + 4 + 8);
        out.putInt(29 + effects.length).put((byte) type).putLong(seq).putLong(time).putLong(synced).putInt(count);
        out.put(effects);
        CRC32C checksum = new CRC32C();
        checksum.update(ByteBuffer.allocate(8).putLong(0, log.logId()));
        checksum.update(out.array(), 0, out.position());
        out.putInt((int) checksum.getValue());
        byte[] tagged = ByteBuffer.allocate(45).putLong(file.fileValue()).put(out.array(), 0, 33).putInt((int) checksum.getValue()).array();
        return out.putLong(Long.reverseBytes(SipHash.hash(log.secret0(), log.secret1(), tagged))).array();
    }

    /** What a copy of the records in {@code file} must look like in a file with the header {@code target}, put together by hand. */
    static byte[] copiedTo(SegmentHeader target, byte[] file) {
        List<byte[]> parts = new ArrayList<>(List.of(target.encode().array()));
        ByteBuffer in = ByteBuffer.wrap(file);
        for (int at = HEADER; at < file.length; at += 4 + in.getInt(at) + 12) {
            byte[] effects = Arrays.copyOfRange(file, at + 33, at + 4 + in.getInt(at));
            parts.add(raw(target, in.get(at + 4), in.getLong(at + 5), in.getLong(at + 13), in.getLong(at + 21), in.getInt(at + 29),
                    effects));
        }
        return join(parts.toArray(byte[][]::new));
    }

    static byte[] join(byte[]... parts) {
        ByteBuffer out = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(part -> part.length).sum());
        for (byte[] part : parts) {
            out.put(part);
        }
        return out.array();
    }
}
