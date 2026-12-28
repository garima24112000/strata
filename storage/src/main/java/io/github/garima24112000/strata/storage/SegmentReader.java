package io.github.garima24112000.strata.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Reads the files of a log in order and checks every record (ADR-004, section 8). It never writes.
 *
 * <p>A bad record in a file that has a successor is always damage, because that file was synced before the next one
 * was created. In the last file it is damage if a later record says that it had been synced; otherwise it is the
 * end of an interrupted write.
 */
final class SegmentReader {
    /** What is wrong with the bytes where a record should be. */
    private record Bad(long offset, String reason) {
    }

    private final RecordHandler handler;
    private final byte[] buffer;
    private final CRC32C recordChecksum = new CRC32C();
    private final CRC32C fileChecksum = new CRC32C();
    /** Up to here the tables hold every write, so the log up to here had been synced. */
    private long checkpoint;
    private long lastSeq;
    private long lastTime;
    private long records;

    SegmentReader(RecordHandler handler, int bufferBytes) {
        this.handler = handler;
        this.buffer = new byte[bufferBytes];
    }

    /**
     * For a log whose first records are in tables (ADR-011, section 7).
     *
     * @param lastSeq the seq before the first file that is read
     * @param lastTime the time of the record there
     */
    void startAt(long lastSeq, long lastTime, long checkpoint) {
        this.lastSeq = lastSeq;
        this.lastTime = lastTime;
        this.checkpoint = checkpoint;
    }

    static void readFully(StorageFile file, ByteBuffer target, long position) throws IOException {
        long at = position;
        while (target.hasRemaining()) {
            int read = file.read(target, at);
            if (read < 0) {
                throw new EOFException("the file ended at offset " + at + " while it was being read");
            }
            at += read;
        }
    }

    long lastSeq() {
        return lastSeq;
    }

    long lastTime() {
        return lastTime;
    }

    long records() {
        return records;
    }

    /** The checksum of the good bytes of the file read last, header included. */
    long fileChecksum() {
        return fileChecksum.getValue();
    }

    /**
     * Reads one file.
     *
     * @param hasSuccessor another file follows, so everything in this one had been synced
     * @return what must be cut from the end of the file, or null if it is good to its end
     */
    LogCut read(String name, StorageFile file, long size, SegmentHeader header, boolean hasSuccessor) throws IOException {
        checkStart(name, header.firstSeq());
        if (header.timeFloor() != lastTime) {
            throw new DamagedLogException(name, 0, header.firstSeq(), "its header says the time before it was "
                    + header.timeFloor() + ", but the records before it end at " + lastTime);
        }
        fileChecksum.reset();
        fileChecksum.update(header.encode());

        Bad bad = readRecords(name, file, size, header);
        if (bad == null) {
            return null;
        }
        long seq = lastSeq + 1;
        if (hasSuccessor) {
            throw new DamagedLogException(name, bad.offset(), seq,
                    bad.reason() + "; the file was synced before the next one was started");
        }
        if (seq <= checkpoint) {
            throw new DamagedLogException(name, bad.offset(), seq, bad.reason() + "; the tables hold everything up to seq " + checkpoint
                    + ", so the log up to there had been synced");
        }
        LaterRecordSearch.Found later =
                new LaterRecordSearch(file, size, bad.offset(), seq, lastTime, header, buffer).find();
        if (later != null) {
            throw new DamagedLogException(name, bad.offset(), seq, bad.reason() + "; the record of seq " + later.seq()
                    + " at offset " + later.offset() + " says that everything up to seq " + later.synced()
                    + " had been synced");
        }
        return new LogCut(name, bad.offset(), seq, size - bad.offset(), bad.reason());
    }

    /** A file must start with the seq after the last one; otherwise records or whole files are missing. */
    void checkStart(String name, long firstSeq) throws DamagedLogException {
        if (firstSeq != lastSeq + 1) {
            throw new DamagedLogException(name, 0, lastSeq + 1,
                    "the file starts at seq " + firstSeq + ", so records are missing before it");
        }
    }

    /** Returns null at a clean end of the file. */
    private Bad readRecords(String name, StorageFile file, long size, SegmentHeader header) throws IOException {
        RecordTag tag = new RecordTag(header);
        long bufferAt = LogFormat.HEADER_BYTES; // the file offset of the buffer's first byte
        int filled = 0;
        long offset = LogFormat.HEADER_BYTES;
        ByteBuffer view = ByteBuffer.wrap(buffer);
        while (offset < size) {
            long rest = size - offset;
            if (rest < LogFormat.LENGTH_BYTES) {
                return new Bad(offset, "the file ends inside a record's length");
            }
            int at = (int) (offset - bufferAt);
            if (at + LogFormat.LENGTH_BYTES > filled) {
                bufferAt = offset;
                filled = fill(file, offset, size);
                at = 0;
            }
            int body = view.getInt(at);
            if (body < LogFormat.MIN_BODY_BYTES || body > LogFormat.MAX_BODY_BYTES) {
                return new Bad(offset, "no record has a length of " + body);
            }
            int total = LogFormat.LENGTH_BYTES + body + LogFormat.END_BYTES;
            if (total > rest) {
                return new Bad(offset, "the file ends inside the record");
            }
            byte[] bytes = buffer;
            if (total > buffer.length) {
                // Larger than the buffer: at most 136 MiB, and known to be in the file.
                bytes = new byte[total];
                readFully(file, ByteBuffer.wrap(bytes), offset);
                at = 0;
            } else if (at + total > filled) {
                bufferAt = offset;
                filled = fill(file, offset, size);
                at = 0;
            }
            if (!checksumIsRight(header.log(), bytes, at, body)) {
                return new Bad(offset, "the record's checksum is wrong");
            }
            if (!tagIsRight(tag, bytes, at, body)) {
                return new Bad(offset, "the record's tag is wrong");
            }
            take(name, offset, bytes, at, body);
            fileChecksum.update(bytes, at, total);
            offset += total;
        }
        return null;
    }

    private int fill(StorageFile file, long offset, long size) throws IOException {
        int length = (int) Math.min(buffer.length, size - offset);
        readFully(file, ByteBuffer.wrap(buffer, 0, length), offset);
        return length;
    }

    private boolean checksumIsRight(LogIdentity log, byte[] bytes, int at, int body) {
        log.restart(recordChecksum);
        recordChecksum.update(bytes, at, LogFormat.LENGTH_BYTES + body);
        return (int) recordChecksum.getValue() == ByteBuffer.wrap(bytes).getInt(at + LogFormat.LENGTH_BYTES + body);
    }

    /** An interrupted write can end anywhere, also inside the tag, so a wrong one is treated like a wrong checksum. */
    private static boolean tagIsRight(RecordTag tag, byte[] bytes, int at, int body) {
        ByteBuffer end = ByteBuffer.wrap(bytes, at + LogFormat.LENGTH_BYTES + body, LogFormat.END_BYTES);
        tag.start(bytes, at);
        return tag.of(end.getInt()) == end.getLong();
    }

    /**
     * Takes a record whose checksum and tag are right. If its fields cannot be right, it is neither an interrupted write nor a
     * changed byte, so it is never cut.
     */
    private void take(String name, long offset, byte[] bytes, int at, int body) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(bytes, at + LogFormat.LENGTH_BYTES, body);
        byte type = in.get();
        if (type != LogFormat.WRITE) {
            throw new StartRefusedException(name + ", offset " + offset + ": a record of the unknown type " + type
                    + ". It is not skipped, because that could lose a write. Nothing was changed.");
        }
        long seq = in.getLong();
        long time = in.getLong();
        long synced = in.getLong();
        int count = in.getInt();
        if (seq != lastSeq + 1 || time < lastTime || synced < 0 || synced >= seq || count < 1) {
            throw new DamagedLogException(name, offset, lastSeq + 1, "the checksum is right, but the record cannot be here"
                    + " (seq " + seq + ", time " + time + " after " + lastTime + ", synced " + synced + ", " + count
                    + " effects)");
        }
        handler.record(seq, time, count, in.slice());
        lastSeq = seq;
        lastTime = time;
        records++;
    }
}
