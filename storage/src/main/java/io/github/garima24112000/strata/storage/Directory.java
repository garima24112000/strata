package io.github.garima24112000.strata.storage;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/**
 * One directory on a disk. Everything {@code storage} does to a disk goes through this interface and
 * {@link StorageFile}, so tests can record the calls, make them fail, or lose what was not synced (ADR-004,
 * section 11).
 *
 * <p>A call that failed is never repeated by the caller (ADR-004, section 7).
 */
public interface Directory extends Closeable {
    /** Makes this the only user of the directory until {@link #close}; refuses if another server uses it. */
    void lock() throws IOException;

    /** The names of the files in the directory, sorted. */
    List<String> list() throws IOException;

    /** Creates a file that must not exist yet. It may vanish in a power failure until {@link #sync}. */
    StorageFile create(String name) throws IOException;

    /** Opens an existing file. */
    StorageFile open(String name) throws IOException;

    /** Renames a file; one that already has the new name is replaced in one step. */
    void rename(String from, String to) throws IOException;

    void delete(String name) throws IOException;

    /** Syncs the directory itself: which names it holds, not what is in the files. */
    void sync() throws IOException;

    /** How many more bytes fit on the disk, as far as the system knows. */
    long usableBytes() throws IOException;

    /** Gives up the lock. Open files are closed by whoever opened them. */
    @Override
    void close() throws IOException;
}
