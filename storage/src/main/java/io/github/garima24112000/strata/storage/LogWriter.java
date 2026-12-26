package io.github.garima24112000.strata.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Appends records to the last file of the log, and starts new files (ADR-004, sections 1, 2 and 4).
 *
 * <ul>
 *   <li>{@link #append} encodes, {@link #flush} writes, {@link #sync} syncs. {@code append} also writes when the
 *       buffer or the file is full, but {@link #writtenSeq} is always the last record that is written completely.
 *   <li>Only the last file can hold records that are not synced: a file is synced before the next one is created.
 *   <li>No record goes into a new file before the directory is synced.
 *   <li>The first failure is final: every later call is refused, and nothing is tried twice. The one exception is
 *       {@link #syncWritten}, which may still sync what was written before a <em>write</em> failed.
 * </ul>
 *
 * <p>For three threads (ADR-004, section 6; ADR-011, section 6): one appends and flushes, and may sync; another may call
 * {@link #syncWritten} at any time; and one at a time may call {@link #deleteThrough}. {@link #written} and {@link #synced} can be read by
 * any thread, everything else only by the first.
 * <ul>
 *   <li>Every sync, and the whole change to a new file, holds one lock. A write does not take it, so a slow sync stops no write.
 *   <li>A sync covers what was completely written before it began, and nothing that was written while it ran.
 *   <li>Whoever waited for the lock does not sync if a sync has failed meanwhile.
 * </ul>
 */
public final class LogWriter implements Closeable {
    /** A file that the log no longer writes to. The one after it is completely created, its name included. */
    record FinishedFile(String name, long lastSeq, long bytes) {
    }

    private final Directory directory;
    private final LogIdentity log;
    private final LogSettings settings;
    private final RecordOutput output;

    /** Held during every sync, and while a new file takes the place of the old one. */
    private final ReentrantLock syncing = new ReentrantLock();
    /** Changed only by the appending thread with {@link #syncing} held, so that thread reads it without. */
    private StorageFile file;
    /** All files but the last one, the oldest first. Added to by the appending thread, taken from by {@link #deleteThrough}. */
    private final ConcurrentLinkedDeque<FinishedFile> finished;
    /** The size and number of all files before this one, deleted or not. Only the appending thread uses them. */
    private long earlierBytes;
    private int earlierFiles;
    /** Of them, what {@link #deleteThrough} has deleted. */
    private final AtomicLong deletedBytes = new AtomicLong();
    private final AtomicInteger deletedFiles = new AtomicInteger();
    /** The size of the file without what is still in the buffer. */
    private long filePosition;
    /** The first seq of the file, which its name says. */
    private long firstSeq;
    private long lastSeq;
    private long lastTime;
    private long appendedBytes;
    private volatile LogPosition written;
    private volatile LogPosition synced;
    private volatile boolean writeFailed;
    /** The first failed sync, or null. */
    private volatile Throwable syncFailure;

    /**
     * @param header the header of {@code file}
     * @param file the last file of the log: synced, and in a synced directory
     * @param finished the files before it, the oldest first
     */
    LogWriter(Directory directory, SegmentHeader header, LogSettings settings, StorageFile file,
            List<FinishedFile> finished, long filePosition, long lastSeq, long lastTime) {
        this.directory = directory;
        this.log = header.log();
        this.settings = settings;
        this.output = new RecordOutput(settings.bufferBytes(), header, this::writeFully);
        this.file = file;
        this.firstSeq = header.firstSeq();
        this.finished = new ConcurrentLinkedDeque<>(finished);
        this.earlierBytes = finished.stream().mapToLong(FinishedFile::bytes).sum();
        this.earlierFiles = finished.size();
        this.filePosition = filePosition;
        this.lastSeq = lastSeq;
        this.lastTime = lastTime;
        this.written = new LogPosition(lastSeq, 0);
        this.synced = written;
    }

    /** Creates a file that is ready for records: its header and its name are on the disk when this returns. */
    static StorageFile createSegment(Directory directory, SegmentHeader header) throws IOException {
        StorageFile file = directory.create(LogFormat.logName(header.firstSeq()));
        boolean ready = false;
        try {
            writeFully(file, header.encode(), 0);
            file.force(true);
            directory.sync();
            ready = true;
            return file;
        } finally {
            if (!ready) {
                file.close();
            }
        }
    }

    static long writeFully(StorageFile file, ByteBuffer source, long position) throws IOException {
        long at = position;
        while (source.hasRemaining()) {
            int written = file.write(source, at);
            if (written <= 0) {
                throw new IOException("the system wrote nothing and gave no reason");
            }
            at += written;
        }
        return at;
    }

    private void writeFully(ByteBuffer source) throws IOException {
        filePosition = writeFully(file, source, filePosition);
    }

    /** Encodes one record behind all earlier ones. It is written at the latest by the next {@link #flush}. */
    public void append(LogRecord record) throws IOException {
        checkUsable();
        long body = (long) LogFormat.BODY_FIXED_BYTES + record.effectBytes();
        long size = bytesOf(record);
        if (record.seq() != lastSeq + 1 || record.time() < lastTime || record.count() < 1
                || record.effectBytes() < LogFormat.MIN_EFFECT_BYTES || body > LogFormat.MAX_BODY_BYTES) {
            throw new IllegalArgumentException("not a record that can follow seq " + lastSeq + " at time " + lastTime
                    + ": seq " + record.seq() + ", time " + record.time() + ", " + record.count() + " effects of "
                    + record.effectBytes() + " bytes");
        }
        boolean ready = false;
        try {
            long used = filePosition + output.buffered();
            if (used > LogFormat.HEADER_BYTES && used + size > settings.segmentBytes()) {
                startNextFile();
            }
            if (!output.hasRoomFor(size)) {
                drain();
            }
            output.startRecord((int) body, record.seq(), record.time(), synced.seq(), record.count());
            record.writeEffects(output);
            long encoded = output.endRecord();
            if (encoded != body) {
                throw new IllegalStateException("the record at seq " + record.seq() + " said it had " + body
                        + " bytes and wrote " + encoded);
            }
            lastSeq = record.seq();
            lastTime = record.time();
            appendedBytes += size;
            ready = true;
        } finally {
            if (!ready) {
                writeFailed = true;
            }
        }
    }

    /** Writes everything appended so far to the operating system. */
    public void flush() throws IOException {
        checkUsable();
        boolean ready = false;
        try {
            drain();
            ready = true;
        } finally {
            if (!ready) {
                writeFailed = true;
            }
        }
    }

    /** Between records only: everything encoded is then written, and complete. */
    private void drain() throws IOException {
        if (output.buffered() > 0) {
            output.drain();
        }
        if (written.seq() != lastSeq) {
            written = new LogPosition(lastSeq, appendedBytes);
        }
    }

    /** Syncs everything written so far. Records that are only appended are not covered. */
    public void sync() throws IOException {
        checkUsable();
        syncWritten();
    }

    /**
     * As {@link #sync}, for any thread, and also after a write has failed: what was written before it can still be made
     * safe (ADR-004, section 7). Never after a failed sync.
     */
    public void syncWritten() throws IOException {
        syncing.lock();
        try {
            forceWritten();
        } finally {
            syncing.unlock();
        }
    }

    /** With {@link #syncing} held. */
    private void forceWritten() throws IOException {
        if (syncFailure != null) { // with its reason: this may be the only failure that is reported
            throw new IllegalStateException("a sync of the log has failed; none is tried again until a restart: " + syncFailure,
                    syncFailure);
        }
        LogPosition through = written; // before the sync: what is written while it runs may not be covered
        try {
            file.force(false);
        } catch (Throwable e) {
            syncFailure = e;
            throw e;
        }
        synced = through;
    }

    private void startNextFile() throws IOException {
        drain();
        syncing.lock(); // a sync that is running uses the old file
        try {
            forceWritten();
            try {
                SegmentHeader header = SegmentHeader.forNewFile(lastSeq + 1, lastTime, log);
                StorageFile next = createSegment(directory, header);
                output.startFile(header);
                earlierBytes += filePosition;
                earlierFiles++;
                finished.addLast(new FinishedFile(LogFormat.logName(firstSeq), lastSeq, filePosition));
                firstSeq = lastSeq + 1;
                StorageFile previous = file;
                file = next;
                filePosition = LogFormat.HEADER_BYTES;
                previous.close();
            } catch (Throwable e) {
                syncFailure = e; // perhaps of the new file's sync; and nothing is left that needs another
                throw e;
            }
        } finally {
            syncing.unlock();
        }
    }

    /**
     * Steps 8 and 9 of ADR-011, section 6: deletes the files that hold no record above {@code checkpoint}, the oldest first, and syncs
     * the directory. The tables hold every write up to it, and the manifest that says so is safe. The last file always stays.
     *
     * <p>After a failure of the log nothing is deleted any more. One thread at a time; the first failure is final.
     *
     * @param stopped asked before each file and before the sync. What is left then is deleted by the next start
     */
    public void deleteThrough(long checkpoint, BooleanSupplier stopped) throws IOException {
        boolean deleted = false;
        for (FinishedFile oldest = finished.peekFirst(); oldest != null && oldest.lastSeq() <= checkpoint; oldest = finished.peekFirst()) {
            if (stopped.getAsBoolean() || hasFailed()) {
                return;
            }
            directory.delete(oldest.name());
            finished.removeFirst();
            deletedBytes.addAndGet(oldest.bytes());
            deletedFiles.incrementAndGet();
            deleted = true;
        }
        if (deleted && !stopped.getAsBoolean()) {
            directory.sync();
        }
    }

    private boolean hasFailed() {
        return writeFailed || syncFailure != null;
    }

    private void checkUsable() {
        if (hasFailed()) {
            throw new IllegalStateException("the log has failed; nothing more is written until a restart");
        }
    }

    /** What {@code record} takes in the log. */
    public static long bytesOf(LogRecord record) {
        return (long) LogFormat.RECORD_OVERHEAD_BYTES + record.effectBytes();
    }

    /** The size of the whole log, with what is appended and not yet written. */
    public long logBytes() {
        return bytesWithDeleted() - deletedBytes();
    }

    /** As {@link #logBytes}, with the files that have been deleted since the start. */
    public long bytesWithDeleted() {
        return earlierBytes + filePosition + output.buffered();
    }

    /** The size of the files deleted since the start. Any thread. */
    public long deletedBytes() {
        return deletedBytes.get();
    }

    /** How many files the log has. */
    public int segments() {
        return segmentsWithDeleted() - deletedSegments();
    }

    /** As {@link #segments}, with the files that have been deleted since the start. */
    public int segmentsWithDeleted() {
        return earlierFiles + 1;
    }

    /** How many files have been deleted since the start. Any thread. */
    public int deletedSegments() {
        return deletedFiles.get();
    }

    /** What all records appended by this process take in the log, written or not. */
    public long appendedBytes() {
        return appendedBytes;
    }

    /** Up to the last record that is written completely. */
    public LogPosition written() {
        return written;
    }

    /** Up to the last record that is known to be synced, with all before it. */
    public LogPosition synced() {
        return synced;
    }

    /** Whether a thread waits for another one's sync to end (tests). */
    boolean hasWaitingThread() {
        return syncing.hasQueuedThreads();
    }

    /** Closes the file, without writing or syncing what is left. No other thread may use the log any more. */
    @Override
    public void close() throws IOException {
        writeFailed = true;
        syncFailure = new IOException("the log is closed");
        file.close();
    }
}
