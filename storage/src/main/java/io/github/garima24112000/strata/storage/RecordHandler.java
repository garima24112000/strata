package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Gets what a start finds (ADR-011, section 7): first the entries of the tables, the newest table first, then every record of the log
 * above the checkpoint, in seq order. Nothing on the disk has been changed while it is called.
 */
@FunctionalInterface
public interface RecordHandler {
    /**
     * @param effects exactly this record's effect bytes; valid only during the call
     * @throws IOException ends the start; nothing has been changed on the disk
     */
    void record(long seq, long time, int count, ByteBuffer effects) throws IOException;

    /** An entry of a table. For each key, element and field the first one that comes is the newest. */
    default void entry(TableEntry entry) throws IOException {
        throw new IllegalStateException("there are tables, and nobody takes what is in them");
    }

    /**
     * All tables have been read, if there are any; the records follow.
     *
     * @param checkpoint K: the tables hold every write up to it; 0 if there are none
     */
    default void tablesRead(long checkpoint) throws IOException {
    }
}
