package io.github.garima24112000.strata.faults;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Passes every call on, and keeps the order of all calls that change something, once each has returned. */
public final class RecordingDisk implements Directory {
    /** What a call did. */
    public enum Kind {
        CREATE,
        WRITE,
        FORCE,
        RENAME,
        DELETE,
        SYNC_DIRECTORY
    }

    /**
     * One call that returned normally.
     *
     * @param name the file; for a rename the new name; empty for the directory
     * @param position where a write began, otherwise 0
     * @param bytes how much a write wrote, otherwise 0
     */
    public record Call(Kind kind, String name, long position, int bytes) {
    }

    private final Directory disk;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final AtomicLong bytesRead = new AtomicLong();

    public RecordingDisk(Directory disk) {
        this.disk = disk;
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The names of the files that were opened, in order; those that were created are not among them. */
    public List<String> opened() {
        return List.copyOf(opened);
    }

    public long bytesRead() {
        return bytesRead.get();
    }

    private void add(Kind kind, String name) {
        calls.add(new Call(kind, name, 0, 0));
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
        StorageFile file = disk.create(name);
        add(Kind.CREATE, name);
        return new RecordingFile(file, name);
    }

    @Override
    public StorageFile open(String name) throws IOException {
        StorageFile file = disk.open(name);
        opened.add(name);
        return new RecordingFile(file, name);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        disk.rename(from, to);
        add(Kind.RENAME, to);
    }

    @Override
    public void delete(String name) throws IOException {
        disk.delete(name);
        add(Kind.DELETE, name);
    }

    @Override
    public void sync() throws IOException {
        disk.sync();
        add(Kind.SYNC_DIRECTORY, "");
    }

    @Override
    public long usableBytes() throws IOException {
        return disk.usableBytes();
    }

    @Override
    public void close() throws IOException {
        disk.close();
    }

    private final class RecordingFile implements StorageFile {
        private final StorageFile file;
        private final String name;

        private RecordingFile(StorageFile file, String name) {
            this.file = file;
            this.name = name;
        }

        @Override
        public int write(ByteBuffer source, long position) throws IOException {
            int written = file.write(source, position);
            calls.add(new Call(Kind.WRITE, name, position, written));
            return written;
        }

        @Override
        public int read(ByteBuffer target, long position) throws IOException {
            int read = file.read(target, position);
            bytesRead.addAndGet(Math.max(read, 0));
            return read;
        }

        @Override
        public void force(boolean metadata) throws IOException {
            file.force(metadata);
            add(Kind.FORCE, name);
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
