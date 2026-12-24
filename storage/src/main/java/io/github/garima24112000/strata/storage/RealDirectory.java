package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * A directory of the real file system.
 *
 * <p>An interrupt closes a Java {@code FileChannel}, so the threads that use these files must never be interrupted;
 * they are stopped by a flag (ADR-004, section 7).
 */
public final class RealDirectory implements Directory {
    /** Holds the lock, and the process id of the server that has it. It stays when the server stops. */
    public static final String LOCK_NAME = "LOCK";

    /**
     * Directories locked by this process. The system's lock belongs to the process, not to the channel: closing any
     * other channel on {@code LOCK} would give it up. So a second attempt inside this process is refused here, before
     * the file is opened.
     */
    private static final Set<Path> LOCKED_HERE = ConcurrentHashMap.newKeySet();

    private final Path path;
    private FileChannel lockChannel;

    private RealDirectory(Path path) {
        this.path = path;
    }

    /**
     * Opens the directory, and creates it if it is missing. A new directory's parent is synced, so the directory
     * cannot vanish in a power failure with a log inside it.
     *
     * @param warnings gets one line if the kind of volume is not known
     * @throws StartRefusedException on a network volume
     */
    public static RealDirectory open(Path directory, Consumer<String> warnings) throws IOException {
        createWithParents(directory.toAbsolutePath().normalize());
        Path real = directory.toRealPath();
        String type = Files.getFileStore(real).type();
        String warning = checkVolume(real, type);
        if (warning != null) {
            warnings.accept(warning);
        }
        RealDirectory opened = new RealDirectory(real);
        // Also if the directory exists but has no log yet: an earlier start may have ended before this sync.
        if (real.getParent() != null && opened.list().stream().noneMatch(LogFormat::isLogName)) {
            syncDirectory(real.getParent());
        }
        return opened;
    }

    /** Returns a warning, or null if there is nothing to say; refuses a network volume. */
    static String checkVolume(Path directory, String type) throws StartRefusedException {
        return switch (VolumeKind.of(type)) {
            case LOCAL -> null;
            case NETWORK -> throw new StartRefusedException(directory + " is on a network volume (" + type
                    + "). A log there could lose writes that were acknowledged, so the server does not start."
                    + " Choose a directory on a local disk.");
            case UNKNOWN -> directory + " is on a volume of a kind that has not been checked (" + type
                    + "). If it is not a local disk, acknowledged writes can be lost.";
        };
    }

    /** One level at a time, each synced into its parent before the next, so an interrupted start can go on. */
    private static void createWithParents(Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        Path parent = directory.getParent();
        if (parent != null) {
            createWithParents(parent);
        }
        Files.createDirectory(directory);
        if (parent != null) {
            syncDirectory(parent);
        }
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    public Path path() {
        return path;
    }

    @Override
    public void lock() throws IOException {
        if (lockChannel != null) {
            throw new IllegalStateException("already locked");
        }
        if (!LOCKED_HERE.add(path)) {
            throw inUse(String.valueOf(ProcessHandle.current().pid()));
        }
        FileChannel channel = null;
        boolean locked = false;
        try {
            channel = FileChannel.open(path.resolve(LOCK_NAME), StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw inUse(readOwner(channel));
            }
            channel.truncate(0);
            ByteBuffer pid = StandardCharsets.US_ASCII.encode(ProcessHandle.current().pid() + "\n");
            while (pid.hasRemaining()) {
                channel.write(pid);
            }
            lockChannel = channel;
            locked = true;
        } finally {
            if (!locked) {
                if (channel != null) {
                    channel.close();
                }
                LOCKED_HERE.remove(path);
            }
        }
    }

    private StartRefusedException inUse(String owner) {
        return new StartRefusedException(path + " is in use by another server (process " + owner + ")");
    }

    private static String readOwner(FileChannel channel) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(32);
        channel.read(buffer, 0);
        String owner = StandardCharsets.US_ASCII.decode(buffer.flip()).toString().strip();
        return owner.isEmpty() ? "unknown" : owner;
    }

    @Override
    public List<String> list() throws IOException {
        try (Stream<Path> files = Files.list(path)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    @Override
    public StorageFile create(String name) throws IOException {
        return new RealFile(FileChannel.open(path.resolve(name), StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                StandardOpenOption.WRITE));
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return new RealFile(FileChannel.open(path.resolve(name), StandardOpenOption.READ, StandardOpenOption.WRITE));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        Files.move(path.resolve(from), path.resolve(to), StandardCopyOption.ATOMIC_MOVE);
    }

    @Override
    public void delete(String name) throws IOException {
        Files.delete(path.resolve(name));
    }

    @Override
    public void sync() throws IOException {
        syncDirectory(path);
    }

    @Override
    public long usableBytes() throws IOException {
        return Files.getFileStore(path).getUsableSpace();
    }

    @Override
    public void close() throws IOException {
        if (lockChannel != null) {
            FileChannel channel = lockChannel;
            lockChannel = null;
            try {
                channel.close();
            } finally {
                LOCKED_HERE.remove(path);
            }
        }
    }

    private record RealFile(FileChannel channel) implements StorageFile {
        @Override
        public int write(ByteBuffer source, long position) throws IOException {
            return channel.write(source, position);
        }

        @Override
        public int read(ByteBuffer target, long position) throws IOException {
            return channel.read(target, position);
        }

        @Override
        public void force(boolean metadata) throws IOException {
            channel.force(metadata);
        }

        @Override
        public long size() throws IOException {
            return channel.size();
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
