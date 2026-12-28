package io.github.garima24112000.strata.faults;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.StartRefusedException;
import io.github.garima24112000.strata.storage.StorageFile;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A disk in memory that records every call, and builds from that record the states a power failure may leave (ADR-005,
 * sections 1 and 2). While it is used it behaves like any disk: what was written can be read. What a power failure keeps
 * of it is decided afterwards, for a failure at any place of the record: {@link #forEachCut}, {@link #cutAt}.
 *
 * <p>The record also holds the beginning and the end of each sync, and what a test {@link #note}s, for example a reply that
 * leaves. So at each place it is known what a client had been told.
 *
 * <p>Safe for use by several threads: the calls are recorded one after the other, but writes go on while a sync runs.
 */
public final class PowerLossDisk implements Directory {
    /** The piece of a file that a power failure keeps or loses as one. */
    public static final int SECTOR = 512;

    /** What the running system shows of a file. */
    private static final class Shown {
        private final int number;
        private byte[] bytes;
        private int size;
        /** Somebody else holds {@link #bytes} too: copy them before the first write. Most files are only read. */
        private boolean shared;

        private Shown(int number, byte[] bytes, boolean shared) {
            this.number = number;
            this.bytes = bytes;
            this.size = bytes.length;
            this.shared = shared;
        }

        private void write(byte[] written, int from) {
            int end = from + written.length;
            if (end > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.max(end, bytes.length + bytes.length / 2));
            } else if (shared) {
                bytes = bytes.clone();
            }
            shared = false;
            System.arraycopy(written, 0, bytes, from, written.length);
            size = Math.max(size, end);
        }

        private byte[] copy() {
            return Arrays.copyOf(bytes, size);
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final List<DiskEvent> journal;
    /** The files that were there, synced, before the journal begins. */
    private final List<DiskEvent.Put> initial;
    /** What deleted files left on the disk before the journal begins. */
    private final List<byte[]> freed;
    private final TreeMap<String, Shown> names = new TreeMap<>();
    private int files;
    private boolean locked;
    private int syncsToFail;
    private int directorySyncsToFail;
    /** Or null. */
    private String failAfterRenameTo;
    private long usable = Long.MAX_VALUE;
    private LongSupplier syncNanos = () -> 0;

    public PowerLossDisk() {
        this(new ArrayList<>(), List.of(), List.of());
    }

    private PowerLossDisk(List<DiskEvent> journal, List<DiskEvent.Put> initial, List<byte[]> freed) {
        this.journal = journal;
        this.initial = initial;
        this.freed = freed;
    }

    /** The disk of a machine that starts again: these files, all of them synced. */
    PowerLossDisk(Map<String, byte[]> content, List<byte[]> freed) {
        this(new ArrayList<>(), new ArrayList<>(), freed);
        content.forEach((name, bytes) -> {
            Shown file = new Shown(files++, bytes, true);
            names.put(name, file);
            initial.add(new DiskEvent.Put(file.number, name, bytes));
        });
    }

    // ---- what a test does with it

    /** The next {@code count} syncs of files fail. What they should have written stays unsynced for good. */
    public void failSyncs(int count) {
        locked(() -> syncsToFail = count);
    }

    /** The next {@code count} syncs of the directory fail. The changes of names that they should have saved stay loose for good. */
    public void failDirectorySyncs(int count) {
        locked(() -> directorySyncsToFail = count);
    }

    /** The first sync of the directory after the next rename to {@code name} fails, as {@link #failDirectorySyncs} says. */
    public void failDirectorySyncAfterRenameTo(String name) {
        locked(() -> failAfterRenameTo = name);
    }

    public void usableBytes(long bytes) {
        locked(() -> usable = bytes);
    }

    /** From now on each sync takes as long as {@code nanos} says; it is asked once for each, while other calls go on. */
    public void syncsTake(LongSupplier nanos) {
        locked(() -> syncNanos = nanos);
    }

    /** Records something that happens now, outside the disk. */
    public void note(Object what) {
        locked(() -> journal.add(new DiskEvent.Note(what)));
    }

    /** The bytes of a file as the running system shows them. */
    public byte[] bytes(String name) {
        lock.lock();
        try {
            return names.get(name).copy();
        } finally {
            lock.unlock();
        }
    }

    /** Puts a file on the disk, synced with its name: for tests that damage or cut one. */
    public void put(String name, byte[] bytes) {
        locked(() -> {
            Shown file = new Shown(files++, bytes.clone(), false);
            names.put(name, file);
            journal.add(new DiskEvent.Put(file.number, name, bytes.clone()));
        });
    }

    private void locked(Runnable change) {
        lock.lock();
        try {
            change.run();
        } finally {
            lock.unlock();
        }
    }

    // ---- what is found afterwards

    /** What a server finds after only the process died: everything written, synced or not. The record goes on. */
    public PowerLossDisk afterProcessCrash() {
        lock.lock();
        try {
            PowerLossDisk next = new PowerLossDisk(new ArrayList<>(journal), initial, freed);
            next.files = files;
            names.forEach((name, file) -> next.names.put(name, new Shown(file.number, file.copy(), false)));
            return next;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The same for a process that died after the first {@code calls} lines of the record.
     *
     * @param inTheNext if the next line is a write, the process died in the middle of it: its first half is there
     */
    public PowerLossDisk afterProcessCrashAt(int calls, boolean inTheNext) {
        List<DiskEvent> all = recorded();
        List<DiskEvent> until = new ArrayList<>(all.subList(0, calls));
        if (inTheNext && calls < all.size() && all.get(calls) instanceof DiskEvent.Write next) {
            until.add(new DiskEvent.Write(next.file(), next.from(), Arrays.copyOf(next.bytes(), next.bytes().length / 2)));
        }
        PowerLossDisk next = new PowerLossDisk(until, initial, freed);
        Map<Integer, Shown> byNumber = new HashMap<>();
        for (DiskEvent.Put put : initial) {
            next.show(put, byNumber);
        }
        for (DiskEvent event : until) {
            switch (event) {
                case DiskEvent.Put put -> next.show(put, byNumber);
                case DiskEvent.Create create -> {
                    Shown file = new Shown(create.file(), new byte[0], false);
                    byNumber.put(create.file(), file);
                    next.names.put(create.name(), file);
                }
                case DiskEvent.Write write -> byNumber.get(write.file()).write(write.bytes(), write.from());
                case DiskEvent.Rename rename -> next.names.put(rename.to(), next.names.remove(rename.from()));
                case DiskEvent.Delete delete -> next.names.remove(delete.name());
                case DiskEvent.SyncBegan began -> { }
                case DiskEvent.SyncEnded ended -> { }
                case DiskEvent.Note note -> { }
            }
        }
        next.files = byNumber.keySet().stream().mapToInt(number -> number + 1).max().orElse(0);
        return next;
    }

    private void show(DiskEvent.Put put, Map<Integer, Shown> byNumber) {
        Shown file = new Shown(put.file(), put.bytes(), true);
        byNumber.put(put.file(), file);
        names.put(put.name(), file);
    }

    /** The plainest power failure, now: everything that was not synced is gone. */
    public PowerLossDisk afterPowerLoss() {
        return cutAt(calls()).nothingKept().disk();
    }

    /** How many places there are for a power failure after a call or a note; 0 is the place before the first one. */
    public int calls() {
        lock.lock();
        try {
            return journal.size();
        } finally {
            lock.unlock();
        }
    }

    /** A power failure right after the first {@code calls} lines of the record. */
    public PowerCut cutAt(int calls) {
        PowerCut cut = new PowerCut(initial, freed);
        for (DiskEvent event : recorded().subList(0, calls)) {
            cut.pass(event);
        }
        return cut;
    }

    /** A power failure at every place, in order. The cut given to {@code each} is valid only during the call. */
    public void forEachCut(Consumer<PowerCut> each) {
        PowerCut cut = new PowerCut(initial, freed);
        each.accept(cut);
        for (DiskEvent event : recorded()) {
            cut.pass(event);
            each.accept(cut);
        }
    }

    /**
     * The same without the places that say nothing new. The beginning of a sync and a {@link #note} change nothing on the disk; so of
     * several places with only those between them, this gives the last one, where a client may have been told the most.
     */
    public void forEachDifferentCut(Consumer<PowerCut> each) {
        PowerCut cut = new PowerCut(initial, freed);
        for (DiskEvent event : recorded()) {
            if (!(event instanceof DiskEvent.Note || event instanceof DiskEvent.SyncBegan)) {
                each.accept(cut);
            }
            cut.pass(event);
        }
        each.accept(cut);
    }

    /** The last lines of the record before a power failure after {@code calls} of them, at most {@code most}, as text. */
    public List<String> recordBefore(int calls, int most) {
        return recorded().subList(Math.max(0, calls - most), calls).stream().map(DiskEvent::toString).toList();
    }

    private List<DiskEvent> recorded() {
        lock.lock();
        try {
            return List.copyOf(journal);
        } finally {
            lock.unlock();
        }
    }

    // ---- the disk itself

    @Override
    public void lock() throws IOException {
        lock.lock();
        try {
            if (locked) {
                throw new StartRefusedException("this disk is in use");
            }
            locked = true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<String> list() {
        lock.lock();
        try {
            return List.copyOf(names.keySet());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public StorageFile create(String name) throws IOException {
        lock.lock();
        try {
            if (names.containsKey(name)) {
                throw new FileAlreadyExistsException(name);
            }
            Shown file = new Shown(files++, new byte[0], false);
            names.put(name, file);
            journal.add(new DiskEvent.Create(file.number, name));
            return new OpenFile(file);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public StorageFile open(String name) throws IOException {
        lock.lock();
        try {
            return new OpenFile(existing(name));
        } finally {
            lock.unlock();
        }
    }

    private Shown existing(String name) throws FileNotFoundException {
        Shown file = names.get(name);
        if (file == null) {
            throw new FileNotFoundException(name);
        }
        return file;
    }

    @Override
    public void rename(String from, String to) throws IOException {
        lock.lock();
        try {
            Shown file = existing(from);
            names.remove(from);
            names.put(to, file);
            journal.add(new DiskEvent.Rename(file.number, from, to));
            if (to.equals(failAfterRenameTo)) {
                directorySyncsToFail = 1;
                failAfterRenameTo = null;
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        lock.lock();
        try {
            journal.add(new DiskEvent.Delete(existing(name).number, name));
            names.remove(name);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void sync() throws IOException {
        boolean fails;
        lock.lock();
        try {
            fails = directorySyncsToFail > 0;
            if (fails) {
                directorySyncsToFail--;
            }
        } finally {
            lock.unlock();
        }
        runSync(DiskEvent.DIRECTORY, fails);
        if (fails) {
            throw new IOException("injected: the sync of the directory failed");
        }
    }

    @Override
    public long usableBytes() {
        lock.lock();
        try {
            return usable;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        locked(() -> locked = false);
    }

    private void runSync(int target, boolean fails) {
        int began;
        LongSupplier time;
        lock.lock();
        try {
            began = journal.size();
            journal.add(new DiskEvent.SyncBegan(target));
            time = syncNanos;
        } finally {
            lock.unlock();
        }
        long end = System.nanoTime() + time.getAsLong();
        for (long left = end - System.nanoTime(); left > 0; left = end - System.nanoTime()) {
            LockSupport.parkNanos(left); // may return early
        }
        locked(() -> journal.add(new DiskEvent.SyncEnded(target, began, fails)));
    }

    private final class OpenFile implements StorageFile {
        private final Shown file;

        private OpenFile(Shown file) {
            this.file = file;
        }

        @Override
        public int write(ByteBuffer source, long position) {
            byte[] written = new byte[source.remaining()];
            source.get(written);
            if (written.length > 0) {
                int from = Math.toIntExact(position);
                locked(() -> {
                    file.write(written, from);
                    journal.add(new DiskEvent.Write(file.number, from, written));
                });
            }
            return written.length;
        }

        @Override
        public int read(ByteBuffer target, long position) {
            lock.lock();
            try {
                if (position >= file.size) {
                    return -1;
                }
                int from = (int) position;
                int length = Math.min(target.remaining(), file.size - from);
                target.put(file.bytes, from, length);
                return length;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void force(boolean metadata) throws IOException {
            boolean fails;
            lock.lock();
            try {
                fails = syncsToFail > 0;
                if (fails) {
                    syncsToFail--;
                }
            } finally {
                lock.unlock();
            }
            runSync(file.number, fails);
            if (fails) {
                throw new IOException("injected: the sync failed");
            }
        }

        @Override
        public long size() {
            lock.lock();
            try {
                return file.size;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            // Nothing to give back; closing is not a sync.
        }
    }
}
