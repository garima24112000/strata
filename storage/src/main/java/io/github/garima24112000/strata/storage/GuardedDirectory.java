package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A directory that several threads sync, the log thread and the flushes (ADR-011, section 6). After a failed sync the system may report
 * success for the next one, although names are missing on the disk. So the syncs run one after the other, and after the first failure
 * every later sync and every deletion is refused, whoever asks.
 */
final class GuardedDirectory implements Directory {
    private final Directory disk;
    private final ReentrantLock syncing = new ReentrantLock();
    /** The first failed sync, or null. Set with {@link #syncing} held. */
    private volatile Throwable failure;

    GuardedDirectory(Directory disk) {
        this.disk = disk;
    }

    @Override
    public void sync() throws IOException {
        syncing.lock();
        try {
            checkUsable();
            try {
                disk.sync();
            } catch (Throwable e) {
                failure = e;
                throw e;
            }
        } finally {
            syncing.unlock();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        checkUsable();
        disk.delete(name);
    }

    private void checkUsable() throws IOException {
        if (failure != null) {
            throw new IOException("a sync of the directory has failed; none is tried again until a restart: " + failure, failure);
        }
    }

    @Override
    public void lock() throws IOException {
        disk.lock();
    }

    @Override
    public List<String> list() throws IOException {
        return disk.list();
    }

    @Override
    public StorageFile create(String name) throws IOException {
        return disk.create(name);
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return disk.open(name);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        disk.rename(from, to);
    }

    @Override
    public long usableBytes() throws IOException {
        return disk.usableBytes();
    }

    @Override
    public void close() throws IOException {
        disk.close();
    }
}
