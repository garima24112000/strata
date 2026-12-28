package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.function.Consumer;

/** Logs in a real directory, for the server's tests: they are opened as in production, with something between the server and the disk. */
public final class RealDiskLogs {
    private RealDiskLogs() {
    }

    /**
     * A log that gives each log file a second name in {@code kept} before it deletes it, so that a test can read the whole log afterwards.
     * If {@code kept} is on another file system (LazyFS), it gets a copy instead. The file with the highest name is not kept: a start deletes it if it was never finished, and nothing is in it.
     */
    public static DurableLog keepingDeletedFiles(Path path, Path kept, LogLevel level, long maxDiskBytes, long segmentBytes,
            MemtableLimits memtables, Consumer<String> info, Consumer<String> warnings) throws IOException {
        Files.createDirectories(kept);
        return DurableLog.open(path, directory -> new Keeping(directory, path, kept), level, maxDiskBytes, segmentBytes, memtables, info, warnings);
    }

    private record Keeping(Directory directory, Path path, Path kept) implements Directory {
        @Override
        public void delete(String name) throws IOException {
            if (name.startsWith("wal-") && directory.list().stream().anyMatch(other -> other.startsWith("wal-") && other.compareTo(name) > 0)) {
                Path link = kept.resolve(name + ".new");
                Files.deleteIfExists(link);
                if (Files.getFileStore(kept).equals(Files.getFileStore(path))) {
                    Files.createLink(link, path.resolve(name));
                } else {
                    Files.copy(path.resolve(name), link);
                }
                Files.move(link, kept.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            directory.delete(name);
        }

        @Override
        public void lock() throws IOException {
            directory.lock();
        }

        @Override
        public List<String> list() throws IOException {
            return directory.list();
        }

        @Override
        public StorageFile create(String name) throws IOException {
            return directory.create(name);
        }

        @Override
        public StorageFile open(String name) throws IOException {
            return directory.open(name);
        }

        @Override
        public void rename(String from, String to) throws IOException {
            directory.rename(from, to);
        }

        @Override
        public void sync() throws IOException {
            directory.sync();
        }

        /** LazyFS does not say how large it is: total and free are 0, and the server would see a full disk. No real volume has a total of 0. */
        @Override
        public long usableBytes() throws IOException {
            return Files.getFileStore(path).getTotalSpace() == 0 ? Files.getFileStore(kept).getUsableSpace() : directory.usableBytes();
        }

        @Override
        public void close() throws IOException {
            directory.close();
        }
    }

    /** Between a server and its real directory: while it is slow, no table is written to its end. Everything else goes on. */
    public static final class SlowTables {
        private volatile GatedDisk disk;

        public DurableLog open(Path path, LogLevel level, long maxDiskBytes, long segmentBytes, MemtableLimits memtables,
                Consumer<String> info, Consumer<String> warnings) throws IOException {
            return DurableLog.open(path, directory -> {
                disk = new GatedDisk(directory);
                return disk;
            }, level, maxDiskBytes, segmentBytes, memtables, info, warnings);
        }

        /** From now on a write to a table does not return. */
        public void stop() {
            disk.hold(Kind.WRITE, "table-");
        }

        public void goOn() {
            disk.release();
        }
    }
}
