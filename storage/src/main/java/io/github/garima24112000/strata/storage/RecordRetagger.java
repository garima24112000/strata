package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Gives records the tags of another file while they are copied to it. Their bytes pass by in pieces of any size, so no
 * buffer is ever sized by a record. Only the tags change.
 */
final class RecordRetagger {
    private final RecordTag tag;
    private final byte[] start = new byte[LogFormat.START_BYTES];
    private final ByteBuffer checksum = ByteBuffer.allocate(LogFormat.CHECKSUM_BYTES);
    private final ByteBuffer newTag = ByteBuffer.allocate(LogFormat.TAG_BYTES);
    /** How many bytes of the current record have passed. */
    private int passed;
    /** Where the current record's checksum stands in it; known once its start has passed. */
    private int checksumAt;

    /** @param target the header of the file the records are copied to */
    RecordRetagger(SegmentHeader target) {
        this.tag = new RecordTag(target);
    }

    /** Changes the tags among the next {@code length} bytes of the records. */
    void retag(byte[] bytes, int from, int length) throws IOException {
        int at = from;
        int end = from + length;
        while (at < end) {
            int part;
            if (passed < LogFormat.START_BYTES) {
                part = Math.min(LogFormat.START_BYTES - passed, end - at);
                System.arraycopy(bytes, at, start, passed, part);
                if (passed + part == LogFormat.START_BYTES) {
                    begin();
                }
            } else if (passed < checksumAt) {
                part = Math.min(checksumAt - passed, end - at);
            } else if (checksum.hasRemaining()) {
                part = Math.min(checksum.remaining(), end - at);
                checksum.put(bytes, at, part);
                if (!checksum.hasRemaining()) {
                    newTag.putLong(0, tag.of(checksum.getInt(0)));
                }
            } else {
                part = Math.min(newTag.remaining(), end - at);
                newTag.get(bytes, at, part);
            }
            at += part;
            passed += part;
            if (passed == checksumAt + LogFormat.END_BYTES && passed > LogFormat.START_BYTES) {
                passed = 0;
            }
        }
    }

    private void begin() throws IOException {
        int body = ByteBuffer.wrap(start).getInt(0);
        if (body < LogFormat.MIN_BODY_BYTES || body > LogFormat.MAX_BODY_BYTES) {
            throw new IOException("a record that was good has a length of " + body + " when it is read a second time");
        }
        checksumAt = LogFormat.LENGTH_BYTES + body;
        tag.start(start, 0);
        checksum.clear();
        newTag.clear();
    }
}
