package io.github.garima24112000.strata.storage;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.TreeMap;

/**
 * A disk in memory that keeps two versions of everything: what the running system shows, and what has really reached
 * the disk. A sync copies the first to the second. After a sync that fails, the data can still be read but counts
 * as written, so a later sync that succeeds does not write it: what Linux does (ADR-004, section 7).
 *
 * <p>{@link #afterPowerLoss} and {@link #afterProcessCrash} give the directory the next server would find. The power loss
 * here is the plainest one, everything not synced is gone; a real one may keep any part of it.
 *
 * <p>Not safe for use by several threads.
 */
public final class ForgetfulDisk implements Directory {
    private static final int PAGE = 4096;

    private static final class Content {
        private byte[] shown = new byte[0];
        private int size;
        private byte[] onDisk = new byte[0];
        private final BitSet dirty = new BitSet();

        private Content copy() {
            Content copy = new Content();
            copy.shown = shown.clone();
            copy.size = size;
            copy.onDisk = onDisk.clone();
            copy.dirty.or(dirty);
            return copy;
        }

        private void sync() {
            byte[] next = Arrays.copyOf(onDisk, size);
            for (int page = dirty.nextSetBit(0); page >= 0; page = dirty.nextSetBit(page + 1)) {
                int from = page * PAGE;
                System.arraycopy(shown, from, next, from, Math.min(PAGE, size - from));
            }
            onDisk = next;
            dirty.clear();
        }
    }

    private TreeMap<String, Content> names = new TreeMap<>();
    private TreeMap<String, Content> namesOnDisk = new TreeMap<>();
    private boolean locked;
    private int syncsToFail;
    private long usable = Long.MAX_VALUE;

    /** The next {@code count} syncs of files fail, and forget what they should have written. */
    public void failSyncs(int count) {
        syncsToFail = count;
    }

    public void usableBytes(long bytes) {
        usable = bytes;
    }

    /** What a server finds after the machine lost its power. */
    public ForgetfulDisk afterPowerLoss() {
        ForgetfulDisk next = new ForgetfulDisk();
        namesOnDisk.forEach((name, content) -> {
            Content kept = new Content();
            kept.shown = content.onDisk.clone();
            kept.size = kept.shown.length;
            kept.onDisk = content.onDisk.clone();
            next.names.put(name, kept);
        });
        next.namesOnDisk = new TreeMap<>(next.names);
        return next;
    }

    /** What a server finds after only the process died: everything written, synced or not. */
    public ForgetfulDisk afterProcessCrash() {
        ForgetfulDisk next = new ForgetfulDisk();
        var copies = new java.util.IdentityHashMap<Content, Content>();
        names.forEach((name, content) -> next.names.put(name, copies.computeIfAbsent(content, Content::copy)));
        namesOnDisk.forEach((name, content) -> next.namesOnDisk.put(name, copies.computeIfAbsent(content, Content::copy)));
        return next;
    }

    /** The bytes of a file as the running system shows them. */
    public byte[] bytes(String name) {
        Content content = names.get(name);
        return Arrays.copyOf(content.shown, content.size);
    }

    /** Puts a file on the disk, fully synced: for tests that damage or cut one. */
    public void put(String name, byte[] bytes) {
        Content content = new Content();
        content.shown = bytes.clone();
        content.size = bytes.length;
        content.onDisk = bytes.clone();
        names.put(name, content);
        namesOnDisk.put(name, content);
    }

    @Override
    public void lock() throws IOException {
        if (locked) {
            throw new StartRefusedException("this disk is in use");
        }
        locked = true;
    }

    @Override
    public List<String> list() {
        return List.copyOf(names.keySet());
    }

    @Override
    public StorageFile create(String name) throws IOException {
        if (names.containsKey(name)) {
            throw new FileAlreadyExistsException(name);
        }
        Content content = new Content();
        names.put(name, content);
        return new MemoryFile(content);
    }

    @Override
    public StorageFile open(String name) throws IOException {
        return new MemoryFile(existing(name));
    }

    private Content existing(String name) throws FileNotFoundException {
        Content content = names.get(name);
        if (content == null) {
            throw new FileNotFoundException(name);
        }
        return content;
    }

    @Override
    public void rename(String from, String to) throws IOException {
        Content content = existing(from);
        names.remove(from);
        names.put(to, content);
    }

    @Override
    public void delete(String name) throws IOException {
        existing(name);
        names.remove(name);
    }

    @Override
    public void sync() {
        namesOnDisk = new TreeMap<>(names);
    }

    @Override
    public long usableBytes() {
        return usable;
    }

    @Override
    public void close() {
        locked = false;
    }

    private final class MemoryFile implements StorageFile {
        private final Content content;

        private MemoryFile(Content content) {
            this.content = content;
        }

        @Override
        public int write(ByteBuffer source, long position) {
            int length = source.remaining();
            if (length == 0) {
                return 0;
            }
            int from = Math.toIntExact(position);
            int end = from + length;
            if (end > content.shown.length) {
                content.shown = Arrays.copyOf(content.shown, Math.max(end, 2 * content.shown.length));
            }
            source.get(content.shown, from, length);
            content.dirty.set(Math.min(from, content.size) / PAGE, (end - 1) / PAGE + 1);
            content.size = Math.max(content.size, end);
            return length;
        }

        @Override
        public int read(ByteBuffer target, long position) {
            if (position >= content.size) {
                return -1;
            }
            int from = (int) position;
            int length = Math.min(target.remaining(), content.size - from);
            target.put(content.shown, from, length);
            return length;
        }

        @Override
        public void force(boolean metadata) throws IOException {
            if (syncsToFail > 0) {
                syncsToFail--;
                content.dirty.clear();
                throw new IOException("injected: the sync failed");
            }
            content.sync();
        }

        @Override
        public long size() {
            return content.size;
        }

        @Override
        public void close() {
            // Nothing to give back; closing is not a sync.
        }
    }
}
