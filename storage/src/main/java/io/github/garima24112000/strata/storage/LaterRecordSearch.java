package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Looks behind a bad record for a later record which proves that the bad one had been synced (ADR-004, section 8).
 *
 * <p>Every offset is tried, also inside values, whose bytes clients choose. The rules on seq, synced and time leave
 * almost nothing of ordinary data; the log id in the checksum stops a value that was made to pass them.
 *
 * <p>The cost has a limit too: a value full of forged records must not make a start take hours. The checksum of the bytes
 * from the bad record on is noted every {@link #BLOCK} bytes, and the checksum of a possible record is computed from
 * two such notes, so each costs one read of at most {@value #BLOCK} + 4 bytes, however long the record says it is.
 */
final class LaterRecordSearch {
    /** @param offset where the record starts in the file */
    record Found(long offset, long seq, long synced) {
    }

    private static final int BLOCK = 256;
    private static final int START_BYTES = LogFormat.LENGTH_BYTES + LogFormat.BODY_FIXED_BYTES;

    private final StorageFile file;
    private final long badOffset;
    private final long size;
    private final long badSeq;
    private final long lastTime;
    private final int idChecksum;
    private final byte[] buffer;
    private final ByteBuffer end = ByteBuffer.allocate(BLOCK + LogFormat.CHECKSUM_BYTES);

    LaterRecordSearch(StorageFile file, long size, long badOffset, long badSeq, long lastTime, LogId logId, byte[] buffer) {
        this.file = file;
        this.size = size;
        this.badOffset = badOffset;
        this.badSeq = badSeq;
        this.lastTime = lastTime;
        this.idChecksum = (int) logId.startRecordChecksum().getValue();
        this.buffer = buffer;
    }

    /** The first later record that says {@code badSeq} had been synced, or null if there is none. */
    Found find() throws IOException {
        long rest = size - badOffset;
        if (rest <= LogFormat.MIN_RECORD_BYTES) {
            return null;
        }
        int[] notes = noteChecksums(rest);
        ByteBuffer view = ByteBuffer.wrap(buffer);
        int checksum = 0; // of the bytes from the bad record up to the offset looked at
        long offset = badOffset;
        long last = size - LogFormat.MIN_RECORD_BYTES;
        while (offset <= last) {
            int filled = (int) Math.min(buffer.length, size - offset);
            SegmentReader.readFully(file, ByteBuffer.wrap(buffer, 0, filled), offset);
            int usable = filled - START_BYTES + 1;
            for (int i = 0; i < usable && offset <= last; i++, offset++) {
                if (offset > badOffset && canBeLater(view, i, offset)) {
                    int body = view.getInt(i);
                    if (hasRightChecksum(notes, checksum, offset, body)) {
                        return new Found(offset, view.getLong(i + 5), view.getLong(i + 21));
                    }
                }
                checksum = Crc32cMath.append(checksum, buffer[i]);
            }
        }
        return null;
    }

    private boolean canBeLater(ByteBuffer in, int at, long offset) {
        int body = in.getInt(at);
        if (body < LogFormat.MIN_BODY_BYTES || body > LogFormat.MAX_BODY_BYTES || in.get(at + 4) != LogFormat.WRITE
                || body > size - offset - LogFormat.LENGTH_BYTES - LogFormat.CHECKSUM_BYTES) {
            return false;
        }
        long seq = in.getLong(at + 5);
        long time = in.getLong(at + 13);
        long synced = in.getLong(at + 21);
        int count = in.getInt(at + 29);
        return seq > badSeq && seq - badSeq <= (offset - badOffset) / LogFormat.MIN_RECORD_BYTES
                && time >= lastTime && synced >= badSeq && synced < seq && count >= 1;
    }

    /** The checksum of the first {@code n * BLOCK} bytes from the bad record on, for every n. */
    private int[] noteChecksums(long rest) throws IOException {
        int[] notes = new int[Math.toIntExact(rest / BLOCK) + 1];
        CRC32C checksum = new CRC32C();
        int step = buffer.length / BLOCK * BLOCK;
        int n = 1;
        for (long done = 0; done < rest; done += step) {
            int length = (int) Math.min(step, rest - done);
            SegmentReader.readFully(file, ByteBuffer.wrap(buffer, 0, length), badOffset + done);
            for (int at = 0; at + BLOCK <= length; at += BLOCK) {
                checksum.update(buffer, at, BLOCK);
                notes[n++] = (int) checksum.getValue();
            }
        }
        return notes;
    }

    /**
     * @param before the checksum of everything between the bad record and {@code offset}
     */
    private boolean hasRightChecksum(int[] notes, int before, long offset, int body) throws IOException {
        int summed = LogFormat.LENGTH_BYTES + body;
        long recordEnd = offset - badOffset + summed;
        int block = (int) (recordEnd / BLOCK);
        int tail = (int) (recordEnd % BLOCK);
        end.clear().limit(tail + LogFormat.CHECKSUM_BYTES);
        SegmentReader.readFully(file, end, badOffset + (long) block * BLOCK);
        int upToEnd = notes[block];
        for (int i = 0; i < tail; i++) {
            upToEnd = Crc32cMath.append(upToEnd, end.get(i));
        }
        // crc(id + record) = shift(crc(id)) ^ crc(record), and crc(record) = crc(up to its end) ^ shift(crc(before it)).
        return end.getInt(tail) == (upToEnd ^ Crc32cMath.shift(before ^ idChecksum, summed));
    }
}
