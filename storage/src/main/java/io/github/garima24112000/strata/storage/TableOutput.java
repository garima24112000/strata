package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Writes the parts of a table, each with its checksum behind it. The bytes go through one buffer of fixed size, so no buffer is
 * sized by an entry.
 */
final class TableOutput {
    private final StorageFile file;
    private final TableHeader header;
    private final ByteBuffer buffer;
    private final CRC32C checksum = new CRC32C();
    /** Where the buffer's first byte goes. */
    private long bufferAt;
    /** The part of the buffer before this position is already in the checksum, or belongs to an earlier part. */
    private int summedTo;

    TableOutput(StorageFile file, TableHeader header, int bufferBytes) {
        this.file = file;
        this.header = header;
        this.buffer = ByteBuffer.allocateDirect(bufferBytes);
    }

    /** The offset of the next byte in the file. */
    long position() {
        return bufferAt + buffer.position();
    }

    /** From here on the bytes belong to one checksum, until {@link #endPart}. */
    void startPart() {
        summedTo = buffer.position();
        TableFormat.restart(checksum, header.logId(), header.fileValue(), position());
    }

    void endPart() throws IOException {
        sumUpToHere();
        putInt((int) checksum.getValue());
        summedTo = buffer.position();
    }

    void drain() throws IOException {
        sumUpToHere();
        bufferAt = LogWriter.writeFully(file, buffer.flip(), bufferAt);
        buffer.clear();
        summedTo = 0;
    }

    private void sumUpToHere() {
        checksum.update(buffer.slice(summedTo, buffer.position() - summedTo));
        summedTo = buffer.position();
    }

    private void makeRoom(int size) throws IOException {
        if (buffer.remaining() < size) {
            drain();
        }
    }

    void putByte(byte value) throws IOException {
        makeRoom(Byte.BYTES);
        buffer.put(value);
    }

    void putInt(int value) throws IOException {
        makeRoom(Integer.BYTES);
        buffer.putInt(value);
    }

    void putLong(long value) throws IOException {
        makeRoom(Long.BYTES);
        buffer.putLong(value);
    }

    /** A 4-byte length and the bytes. */
    void putBytes(byte[] value) throws IOException {
        putInt(value.length);
        putRaw(ByteBuffer.wrap(value));
    }

    void putRaw(ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            makeRoom(1);
            int part = Math.min(buffer.remaining(), bytes.remaining());
            buffer.put(bytes.slice(bytes.position(), part));
            bytes.position(bytes.position() + part);
        }
    }
}
