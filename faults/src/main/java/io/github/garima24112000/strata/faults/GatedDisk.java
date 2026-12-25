package io.github.garima24112000.strata.faults;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Passes every call on, one at a time, and lets a test hold the calls of some kinds, or make the next call of a kind fail. It is safe
 * while a log thread uses it: {@link #between} looks at the disk behind it between two calls.
 */
public final class GatedDisk implements Directory {
    private final Directory disk;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final EnumSet<Kind> held = EnumSet.noneOf(Kind.class);
    private int waiting;
    private Kind failNext;
    private int worksBefore;
    private int calls;

    public GatedDisk(Directory disk) {
        this.disk = disk;
    }

    private interface Action<T> {
        T run() throws IOException;
    }

    /** From now on a sync of a file waits until {@link #release}. */
    public void hold() {
        hold(Kind.FORCE);
    }

    /** From now on a call of this kind waits until {@link #release}, and calls of other kinds go on. */
    public void hold(Kind kind) {
        set(() -> held.add(kind));
    }

    public void release() {
        set(held::clear);
    }

    /** Lets the calls of this kind go on, and no others. */
    public void release(Kind kind) {
        set(() -> held.remove(kind));
    }

    /** The next call of this kind does nothing and fails; later ones work. */
    public void failNext(Kind kind) {
        failAfter(0, kind);
    }

    /** The next {@code works} calls of this kind work, the one after them does nothing and fails, and later ones work. */
    public void failAfter(int works, Kind kind) {
        set(() -> {
            failNext = kind;
            worksBefore = works;
        });
    }

    private void set(Runnable change) {
        lock.lock();
        try {
            change.run();
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** How many calls are held now. */
    public int heldCalls() {
        return between(() -> waiting);
    }

    /** Waits until a call is held. A test's own time limit ends the wait if none comes. */
    public void awaitHeld() throws InterruptedException {
        lock.lock();
        try {
            while (waiting == 0) {
                changed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Runs {@code read} while no call is running (one that is held does not count). */
    public <T> T between(Supplier<T> read) {
        lock.lock();
        try {
            return read.get();
        } finally {
            lock.unlock();
        }
    }

    /** Calls so far that change something, the failed one included. */
    public int calls() {
        return between(() -> calls);
    }

    private <T> T change(Kind kind, Action<T> action) throws IOException {
        lock.lock();
        try {
            calls++;
            if (held.contains(kind)) {
                waiting++;
                changed.signalAll();
                while (held.contains(kind)) {
                    changed.awaitUninterruptibly();
                }
                waiting--;
            }
            if (kind == failNext && worksBefore-- == 0) {
                failNext = null;
                throw new IOException("injected: " + kind + " failed");
            }
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    private <T> T look(Action<T> action) throws IOException {
        lock.lock();
        try {
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    private static Action<Void> of(IoRunnable action) {
        return () -> {
            action.run();
            return null;
        };
    }

    private interface IoRunnable {
        void run() throws IOException;
    }

    @Override
    public void lock() throws IOException {
        look(of(disk::lock));
    }

    @Override
    public List<String> list() throws IOException {
        return look(disk::list);
    }

    @Override
    public StorageFile create(String name) throws IOException {
        return new GatedFile(change(Kind.CREATE, () -> disk.create(name)));
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return new GatedFile(look(() -> disk.open(name)));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        change(Kind.RENAME, of(() -> disk.rename(from, to)));
    }

    @Override
    public void delete(String name) throws IOException {
        change(Kind.DELETE, of(() -> disk.delete(name)));
    }

    @Override
    public void sync() throws IOException {
        change(Kind.SYNC_DIRECTORY, of(disk::sync));
    }

    @Override
    public long usableBytes() throws IOException {
        return look(disk::usableBytes);
    }

    @Override
    public void close() throws IOException {
        look(of(disk::close));
    }

    private final class GatedFile implements StorageFile {
        private final StorageFile file;

        private GatedFile(StorageFile file) {
            this.file = file;
        }

        @Override
        public int write(ByteBuffer source, long position) throws IOException {
            return change(Kind.WRITE, () -> file.write(source, position));
        }

        @Override
        public int read(ByteBuffer target, long position) throws IOException {
            return look(() -> file.read(target, position));
        }

        @Override
        public void force(boolean metadata) throws IOException {
            change(Kind.FORCE, of(() -> file.force(metadata)));
        }

        @Override
        public long size() throws IOException {
            return look(file::size);
        }

        @Override
        public void close() throws IOException {
            look(of(file::close));
        }
    }
}
