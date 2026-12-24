package io.github.garima24112000.strata.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Appends records to the last file of the log, and starts new files (ADR-004, sections 1, 2 and 4).
 *
 * <ul>
 *   <li>{@link #append} encodes, {@link #flush} writes, {@link #sync} syncs. {@code append} also writes when the
 *       buffer or the file is full, but {@link #writtenSeq} is always the last record that is written completely.
 *   <li>Only the last file can hold records that are not synced: a file is synced before the next one is created.
 *   <li>No record goes into a new file before the directory is synced.
 *   <li>The first failure is final: every later call is refused, and nothing is tried twice.
 * </ul>
 *
 * <p>For one thread at a time.
 */
public final class LogWriter implements Closeable {
    private final Directory directory;
    private final LogIdentity log;
    private final LogSettings settings;
    private final RecordOutput output;

    private StorageFile file;
    /** The size of all files before the last one. */
    private long earlierBytes;
    /** The size of the file without what is still in the buffer. */
    private long filePosition;
    private long lastSeq;
    private long lastTime;
    private long writtenSeq;
    private long syncedSeq;
    private boolean failed;

    /**
     * @param file the last file of the log: synced, and in a synced directory
     * @param earlierBytes the size of all files before it
     */
    LogWriter(Directory directory, LogIdentity log, LogSettings settings, StorageFile file, long earlierBytes,
            long filePosition, long lastSeq, long lastTime) {
        this.directory = directory;
        this.log = log;
        this.settings = settings;
        this.output = new RecordOutput(settings.bufferBytes(), log, this::writeFully);
        this.file = file;
        this.earlierBytes = earlierBytes;
        this.filePosition = filePosition;
        this.lastSeq = lastSeq;
        this.lastTime = lastTime;
        this.writtenSeq = lastSeq;
        this.syncedSeq = lastSeq;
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
        failed = true; // until everything below has worked
        long used = filePosition + output.buffered();
        if (used > LogFormat.HEADER_BYTES && used + size > settings.segmentBytes()) {
            startNextFile();
        }
        if (!output.hasRoomFor(size)) {
            drain();
        }
        output.startRecord((int) body, record.seq(), record.time(), syncedSeq, record.count());
        record.writeEffects(output);
        long encoded = output.endRecord();
        if (encoded != body) {
            throw new IllegalStateException("the record at seq " + record.seq() + " said it had " + body
                    + " bytes and wrote " + encoded);
        }
        lastSeq = record.seq();
        lastTime = record.time();
        failed = false;
    }

    /** Writes everything appended so far to the operating system. */
    public void flush() throws IOException {
        checkUsable();
        failed = true;
        drain();
        failed = false;
    }

    /** Between records only: everything encoded is then written, and complete. */
    private void drain() throws IOException {
        if (output.buffered() > 0) {
            output.drain();
        }
        writtenSeq = lastSeq;
    }

    /** Syncs everything written so far. Records that are only appended are not covered. */
    public void sync() throws IOException {
        checkUsable();
        failed = true;
        syncWritten();
        failed = false;
    }

    private void syncWritten() throws IOException {
        long through = writtenSeq;
        file.force(false);
        syncedSeq = through;
    }

    private void startNextFile() throws IOException {
        drain();
        syncWritten();
        StorageFile next = createSegment(directory, new SegmentHeader(lastSeq + 1, lastTime, log));
        StorageFile previous = file;
        file = next;
        earlierBytes += filePosition;
        filePosition = LogFormat.HEADER_BYTES;
        previous.close();
    }

    private void checkUsable() {
        if (failed) {
            throw new IllegalStateException("the log has failed; nothing more is written until a restart");
        }
    }

    /** What {@code record} takes in the log. */
    public static long bytesOf(LogRecord record) {
        return (long) LogFormat.RECORD_OVERHEAD_BYTES + record.effectBytes();
    }

    /** The size of the whole log, with what is appended and not yet written. */
    public long logBytes() {
        return earlierBytes + filePosition + output.buffered();
    }

    /** The last record that is written completely. */
    public long writtenSeq() {
        return writtenSeq;
    }

    /** The last record that is known to be synced, with all before it. */
    public long syncedSeq() {
        return syncedSeq;
    }

    /** Closes the file, without writing or syncing what is left. */
    @Override
    public void close() throws IOException {
        failed = true;
        file.close();
    }
}
