package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Where a record's effects are written to. The bytes go through one buffer of fixed size, which is written to the file
 * whenever it is full, so no buffer is ever sized by a record (ADR-004, section 1).
 */
public final class RecordOutput {
    /** Writes the whole buffer to the file and empties it. */
    interface Drain {
        void drain(ByteBuffer full) throws IOException;
    }

    private final ByteBuffer buffer;
    private final Drain drain;
    private final LogIdentity log;
    /** Of the file the records go to. */
    private RecordTag tag;
    private final CRC32C checksum = new CRC32C();
    private final ByteBuffer start = ByteBuffer.allocate(LogFormat.START_BYTES);
    /** The part of the buffer before this position is already in the checksum, or belongs to an earlier record. */
    private int summedTo;
    private long bytes;

    /** @param file the header of the file the records go to */
    RecordOutput(int bufferBytes, SegmentHeader file, Drain drain) {
        this.buffer = ByteBuffer.allocateDirect(bufferBytes);
        this.log = file.log();
        this.tag = new RecordTag(file);
        this.drain = drain;
    }

    /** From now on the records go to another file of the same log. Between records only, with nothing buffered. */
    void startFile(SegmentHeader file) {
        tag = new RecordTag(file);
    }

    /** Bytes that are encoded but not yet written to the file. */
    int buffered() {
        return buffer.position();
    }

    boolean hasRoomFor(long recordBytes) {
        return recordBytes <= buffer.remaining();
    }

    void drain() throws IOException {
        sumUpToHere();
        buffer.flip();
        drain.drain(buffer);
        buffer.clear();
        summedTo = 0;
    }

    void startRecord(int bodyBytes, long seq, long time, long synced, int count) throws IOException {
        log.restart(checksum);
        summedTo = buffer.position();
        start.clear();
        start.putInt(bodyBytes).put(LogFormat.WRITE).putLong(seq).putLong(time).putLong(synced).putInt(count);
        tag.start(start.array(), 0);
        makeRoom(LogFormat.START_BYTES);
        buffer.put(start.flip());
        bytes = LogFormat.BODY_FIXED_BYTES;
    }

    /** Adds the checksum and the tag, and returns how many bytes the body had. */
    long endRecord() throws IOException {
        long body = bytes;
        sumUpToHere();
        int sum = (int) checksum.getValue();
        putInt(sum);
        putLong(tag.of(sum));
        summedTo = buffer.position();
        return body;
    }

    private void sumUpToHere() {
        checksum.update(buffer.slice(summedTo, buffer.position() - summedTo));
        summedTo = buffer.position();
    }

    private void makeRoom(int size) throws IOException {
        if (buffer.remaining() < size) {
            drain();
        }
        bytes += size;
    }

    public void putByte(byte value) throws IOException {
        makeRoom(Byte.BYTES);
        buffer.put(value);
    }

    public void putInt(int value) throws IOException {
        makeRoom(Integer.BYTES);
        buffer.putInt(value);
    }

    public void putLong(long value) throws IOException {
        makeRoom(Long.BYTES);
        buffer.putLong(value);
    }

    /** The bytes alone; a length in front of them is a separate {@link #putInt}. */
    public void putBytes(byte[] value) throws IOException {
        int done = 0;
        while (done < value.length) {
            if (!buffer.hasRemaining()) {
                drain();
            }
            int part = Math.min(buffer.remaining(), value.length - done);
            buffer.put(value, done, part);
            done += part;
        }
        bytes += value.length;
    }
}
