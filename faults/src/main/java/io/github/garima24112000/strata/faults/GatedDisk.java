package io.github.garima24112000.strata.faults;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Passes every call on, one at a time, and lets a test hold the calls of some kinds, also only those to some files, or make the next call of a kind
 * fail. It is safe
 * while a log thread uses it: {@link #between} looks at the disk behind it between two calls.
 */
public final class GatedDisk implements Directory {
    private final Directory disk;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Set<Gate> held = new HashSet<>();
    private int waiting;
    private Gate failNext;
    private int worksBefore;
    private int calls;

    public GatedDisk(Directory disk) {
        this.disk = disk;
    }

    /** Calls of one kind to the files whose names begin with {@code names}; a sync of the directory has the empty name. */
    private record Gate(Kind kind, String names) {
        private boolean covers(Kind called, String name) {
            return kind == called && name.startsWith(names);
        }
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
        hold(kind, "");
    }

    /** The same only for files whose names begin with {@code names}. For a rename the new name counts. */
    public void hold(Kind kind, String names) {
        set(() -> held.add(new Gate(kind, names)));
    }

    public void release() {
        set(held::clear);
    }

    /** Lets the calls of this kind go on, and no others. */
    public void release(Kind kind) {
        set(() -> held.removeIf(gate -> gate.kind() == kind));
    }

    /** Ends one {@link #hold(Kind, String)}. */
    public void release(Kind kind, String names) {
        set(() -> held.remove(new Gate(kind, names)));
    }

    /** The next call of this kind does nothing and fails; later ones work. */
    public void failNext(Kind kind) {
        failNext(kind, "");
    }

    /** The same only for files whose names begin with {@code names}. */
    public void failNext(Kind kind, String names) {
        set(() -> {
            failNext = new Gate(kind, names);
            worksBefore = 0;
        });
    }

    /** The next {@code works} calls of this kind work, the one after them does nothing and fails, and later ones work. */
    public void failAfter(int works, Kind kind) {
        set(() -> {
            failNext = new Gate(kind, "");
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

    private boolean isHeld(Kind kind, String name) {
        return held.stream().anyMatch(gate -> gate.covers(kind, name));
    }

    private <T> T change(Kind kind, String name, Action<T> action) throws IOException {
        lock.lock();
        try {
            calls++;
            if (isHeld(kind, name)) {
                waiting++;
                changed.signalAll();
                while (isHeld(kind, name)) {
                    changed.awaitUninterruptibly();
                }
                waiting--;
            }
            if (failNext != null && failNext.covers(kind, name) && worksBefore-- == 0) {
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
        return new GatedFile(change(Kind.CREATE, name, () -> disk.create(name)), name);
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return new GatedFile(look(() -> disk.open(name)), name);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        change(Kind.RENAME, to, of(() -> disk.rename(from, to)));
    }

    @Override
    public void delete(String name) throws IOException {
        change(Kind.DELETE, name, of(() -> disk.delete(name)));
    }

    @Override
    public void sync() throws IOException {
        change(Kind.SYNC_DIRECTORY, "", of(disk::sync));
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
        /** The name it was opened by. */
        private final String name;

        private GatedFile(StorageFile file, String name) {
            this.file = file;
            this.name = name;
        }

        @Override
        public int write(ByteBuffer source, long position) throws IOException {
            return change(Kind.WRITE, name, () -> file.write(source, position));
        }

        @Override
        public int read(ByteBuffer target, long position) throws IOException {
            return look(() -> file.read(target, position));
        }

        @Override
        public void force(boolean metadata) throws IOException {
            change(Kind.FORCE, name, of(() -> file.force(metadata)));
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
