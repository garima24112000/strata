package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Looks behind a bad record for a later record which proves that the bad one had been synced (ADR-004, section 8).
 *
 * <p>Every offset is tried, also inside values, whose bytes clients choose. What stands at an offset counts only if it passes
 * every rule and its tag is right; whatever fails one is passed over, never a reason to stop. The tag covers the synced
 * field, so a right one proves what the field says, also when the rest of that record is torn or damaged. Its body
 * is therefore not read, and one offset costs at most one read of {@value LogFormat#END_BYTES} bytes, however long the
 * record says it is: a value full of forged records cannot make a start take hours.
 */
final class LaterRecordSearch {
    /** @param offset where the record starts in the file */
    record Found(long offset, long seq, long synced) {
    }

    private final StorageFile file;
    private final long badOffset;
    private final long size;
    private final long badSeq;
    private final long lastTime;
    private final LogIdentity log;
    private final byte[] buffer;
    private final ByteBuffer end = ByteBuffer.allocate(LogFormat.END_BYTES);
    private final byte[] tagged = new byte[LogFormat.START_BYTES + LogFormat.CHECKSUM_BYTES];

    LaterRecordSearch(StorageFile file, long size, long badOffset, long badSeq, long lastTime, LogIdentity log,
            byte[] buffer) {
        this.file = file;
        this.size = size;
        this.badOffset = badOffset;
        this.badSeq = badSeq;
        this.lastTime = lastTime;
        this.log = log;
        this.buffer = buffer;
    }

    /** The first later record that says {@code badSeq} had been synced, or null if there is none. */
    Found find() throws IOException {
        ByteBuffer view = ByteBuffer.wrap(buffer);
        long offset = badOffset + 1;
        long last = size - LogFormat.MIN_RECORD_BYTES;
        while (offset <= last) {
            int filled = (int) Math.min(buffer.length, size - offset);
            SegmentReader.readFully(file, ByteBuffer.wrap(buffer, 0, filled), offset);
            int usable = filled - LogFormat.START_BYTES + 1;
            for (int i = 0; i < usable && offset <= last; i++, offset++) {
                if (canBeLater(view, i, offset) && tagIsRight(i, offset + LogFormat.LENGTH_BYTES + view.getInt(i))) {
                    return new Found(offset, view.getLong(i + 5), view.getLong(i + 21));
                }
            }
        }
        return null;
    }

    private boolean canBeLater(ByteBuffer in, int at, long offset) {
        int body = in.getInt(at);
        if (body < LogFormat.MIN_BODY_BYTES || body > LogFormat.MAX_BODY_BYTES || in.get(at + 4) != LogFormat.WRITE
                || body > size - offset - LogFormat.LENGTH_BYTES - LogFormat.END_BYTES) {
            return false;
        }
        long seq = in.getLong(at + 5);
        long time = in.getLong(at + 13);
        long synced = in.getLong(at + 21);
        int count = in.getInt(at + 29);
        return seq > badSeq && seq - badSeq <= (offset - badOffset) / LogFormat.MIN_RECORD_BYTES
                && time >= lastTime && synced >= badSeq && synced < seq && count >= 1;
    }

    /** @param endOffset where the record's checksum should be, and its tag behind it */
    private boolean tagIsRight(int at, long endOffset) throws IOException {
        SegmentReader.readFully(file, end.clear(), endOffset);
        System.arraycopy(buffer, at, tagged, 0, LogFormat.START_BYTES);
        end.get(0, tagged, LogFormat.START_BYTES, LogFormat.CHECKSUM_BYTES);
        return Long.reverseBytes(end.getLong(LogFormat.CHECKSUM_BYTES)) == log.tag(tagged);
    }
}
