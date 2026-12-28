package io.github.garima24112000.strata.faults;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Passes every call on, except that one chosen call goes wrong. Calls that change something (create, write, force,
 * rename, delete, sync of the directory) are counted from 1. Safe for several threads if the disk behind it is.
 */
public final class FailingDisk implements Directory {
    /** What happens at the chosen call. */
    public enum Fault {
        /** The call does nothing and throws an {@link IOException}. */
        ERROR,
        /** A write writes half of what it was given and returns; any other call works. */
        SHORT_WRITE,
        /** The call waits until {@link FailingDisk#endStall}, then works. */
        STALL,
        /** The process ends before the call: it and every later one throws {@link ProcessStopped}. */
        STOP,
        /** As {@link #STOP}, but a write first writes half of what it was given. */
        STOP_HALF_WAY
    }

    /** Thrown instead of ending the process. */
    public static final class ProcessStopped extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private ProcessStopped() {
            super("injected: the process stopped here");
        }
    }

    private final Directory disk;
    private final int faultAt;
    private final Fault fault;
    private final CountDownLatch stallReached = new CountDownLatch(1);
    private final CountDownLatch stallEnded = new CountDownLatch(1);
    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean stopped;
    private volatile String failed;

    /** @param faultAt the number of the call that goes wrong, from 1; 0 for none */
    public FailingDisk(Directory disk, int faultAt, Fault fault) {
        this.disk = disk;
        this.faultAt = faultAt;
        this.fault = fault;
    }

    /** How many calls have been counted. */
    public int calls() {
        return calls.get();
    }

    /** What failed with {@link Fault#ERROR}: the kind of the call and the file; null before. */
    public String failedCall() {
        return failed;
    }

    /** Waits until the chosen call has begun to stall. */
    public void awaitStall() throws InterruptedException {
        stallReached.await();
    }

    public void endStall() {
        stallEnded.countDown();
    }

    /** Counts a call; returns true if it is a write that must be cut in half. */
    private boolean next(Kind kind, String name) throws IOException {
        boolean write = kind == Kind.WRITE;
        if (stopped) {
            throw new ProcessStopped();
        }
        int call = calls.incrementAndGet();
        if (call != faultAt) {
            return false;
        }
        switch (fault) {
            case ERROR -> {
                failed = (kind + " " + name).strip();
                throw new IOException("injected: call " + call + " failed: " + failed);
            }
            case STALL -> {
                stallReached.countDown();
                try {
                    stallEnded.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException("a log thread was interrupted", e);
                }
                return false;
            }
            case SHORT_WRITE -> {
                return write;
            }
            case STOP, STOP_HALF_WAY -> {
                stopped = true;
                if (write && fault == Fault.STOP_HALF_WAY) {
                    return true;
                }
                throw new ProcessStopped();
            }
        }
        throw new AssertionError(fault);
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
        next(Kind.CREATE, name);
        return new FailingFile(name, disk.create(name));
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return new FailingFile(name, disk.open(name));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        next(Kind.RENAME, to);
        disk.rename(from, to);
    }

    @Override
    public void delete(String name) throws IOException {
        next(Kind.DELETE, name);
        disk.delete(name);
    }

    @Override
    public void sync() throws IOException {
        next(Kind.SYNC_DIRECTORY, "");
        disk.sync();
    }

    @Override
    public long usableBytes() throws IOException {
        return disk.usableBytes();
    }

    @Override
    public void close() throws IOException {
        disk.close();
    }

    private final class FailingFile implements StorageFile {
        private final String name;
        private final StorageFile file;

        private FailingFile(String name, StorageFile file) {
            this.name = name;
            this.file = file;
        }

        @Override
        public int write(ByteBuffer source, long position) throws IOException {
            if (!next(Kind.WRITE, name)) {
                return file.write(source, position);
            }
            int length = source.remaining() / 2;
            ByteBuffer half = source.slice(source.position(), length);
            while (half.hasRemaining()) {
                file.write(half, position + half.position());
            }
            if (stopped) {
                throw new ProcessStopped();
            }
            source.position(source.position() + length);
            return length;
        }

        @Override
        public int read(ByteBuffer target, long position) throws IOException {
            return file.read(target, position);
        }

        @Override
        public void force(boolean metadata) throws IOException {
            next(Kind.FORCE, name);
            file.force(metadata);
        }

        @Override
        public long size() throws IOException {
            return file.size();
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
