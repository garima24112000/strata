package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Gets every record of the log, in seq order, while it is read at the start. */
@FunctionalInterface
public interface RecordHandler {
    /**
     * @param effects exactly this record's effect bytes; valid only during the call
     * @throws IOException ends the start; nothing has been changed on the disk
     */
    void record(long seq, long time, int count, ByteBuffer effects) throws IOException;
}
