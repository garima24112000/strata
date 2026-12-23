package io.github.garima24112000.strata.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/** One open file of a {@link Directory}. */
public interface StorageFile extends Closeable {
    /** Writes some of the remaining bytes at {@code position}; like the system call, it may write fewer than asked. */
    int write(ByteBuffer source, long position) throws IOException;

    /** Reads some bytes from {@code position} on; -1 at or after the end of the file. */
    int read(ByteBuffer target, long position) throws IOException;

    /**
     * Asks the disk to keep everything written so far. After a failure the file must not be used again: a
     * second call may report success for data that is lost (ADR-004, section 7).
     *
     * @param metadata also the file's metadata that is not needed to read the data back
     */
    void force(boolean metadata) throws IOException;

    long size() throws IOException;
}
