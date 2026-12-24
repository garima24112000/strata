package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.LogRecord;
import io.github.garima24112000.strata.storage.LogWriter;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * The commit stage that writes the log, at the level {@code always} (ADR-004, sections 4, 5 and 7).
 *
 * <p>One thread takes what is queued as a batch, writes it, syncs it, and only then reports its last seq. What arrives
 * during a sync is the next batch, so batches grow with the load and nobody waits for a timer.
 *
 * <p>The first failure of anything is final. The whole batch fails, also records of it that were written; nothing is
 * tried again, and nothing more is written or reported until a restart.
 *
 * <p>An interrupt would close the log's file, so the thread is never interrupted: it stops by a flag.
 */
final class LogCommitStage implements CommitStage {
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(10);
    /** A larger record is a batch of its own. */
    private static final long BATCH_BYTES = 4L << 20;

    private final LogWriter writer;
    private final Directory directory;
    private final long maxLogBytes;
    private final Consumer<String> warnings;
    private final Thread thread = Thread.ofPlatform().name("strata-log-writer").daemon(true).unstarted(this::run);
    private final ConcurrentLinkedQueue<CommitRecord> queue = new ConcurrentLinkedQueue<>();
    private volatile CommitListener listener;
    private volatile boolean closing;
    private volatile boolean failed;
    /** Executor thread only. */
    private long lastSubmitted;
    /** Log thread only, as the writer is once the thread has started. */
    private boolean warnedHalfFull;

    /** @param directory closed, and so unlocked, by {@link #close} */
    LogCommitStage(LogWriter writer, Directory directory, long maxLogBytes, Consumer<String> warnings) {
        this.writer = writer;
        this.directory = directory;
        this.maxLogBytes = maxLogBytes;
        this.warnings = warnings;
        this.lastSubmitted = writer.written().seq();
    }

    @Override
    public boolean persists() {
        return true;
    }

    @Override
    public void start(CommitListener listener) {
        if (this.listener != null) {
            throw new IllegalStateException("already started");
        }
        this.listener = listener;
        thread.start();
    }

    @Override
    public void submit(CommitRecord record) {
        if (record.seq() != lastSubmitted + 1) {
            throw new IllegalArgumentException("record seq " + record.seq() + " submitted; expected " + (lastSubmitted + 1));
        }
        lastSubmitted = record.seq();
        if (!failed) { // the executor has not heard of the failure yet; this record is behind it
            queue.add(record);
            LockSupport.unpark(thread);
        }
    }

    private void run() {
        while (true) {
            // The flag before the queue: close() comes after the last submit (journal, step 2.3).
            boolean closingSeen = closing;
            CommitRecord first = queue.peek();
            if (first == null) {
                if (closingSeen) {
                    return;
                }
                LockSupport.park(this);
                continue;
            }
            long last;
            try {
                last = writeBatch();
            } catch (Throwable e) { // also a bug: the thread must not end without a report
                fail(first.seq(), e);
                return;
            }
            listener.committedThrough(last);
        }
    }

    /** Writes and syncs what is queued, up to the size of a batch; returns the last seq. */
    private long writeBatch() throws IOException {
        long last = 0;
        long bytes = 0;
        CommitRecord next;
        while ((next = queue.peek()) != null) {
            LogRecord record = EffectCodec.toLog(next);
            long size = LogWriter.bytesOf(record);
            if (bytes > 0 && bytes + size > BATCH_BYTES) {
                break;
            }
            checkLimit(size);
            writer.append(record);
            queue.remove();
            last = next.seq();
            bytes += size;
        }
        writer.flush();
        writer.sync();
        return last;
    }

    private void checkLimit(long size) throws IOException {
        long after = writer.logBytes() + size;
        if (after > maxLogBytes) {
            throw new IOException("the log would grow to " + after + " bytes, above the limit of " + maxLogBytes
                    + " (--max-log-bytes)");
        }
        if (!warnedHalfFull && after > maxLogBytes / 2) {
            warnedHalfFull = true;
            warnings.accept("the log has reached half of its limit of " + maxLogBytes
                    + " bytes (--max-log-bytes); at the limit the server accepts no more writes");
        }
    }

    private void fail(long seq, Throwable cause) {
        failed = true;
        queue.clear();
        warnings.accept("writing the log failed at seq " + seq + "; no writes are accepted until a restart: " + cause);
        listener.failedFrom(seq, cause);
    }

    /** Everything submitted is written and synced when this returns, unless the log has failed. */
    @Override
    public void close() {
        closing = true;
        LockSupport.unpark(thread);
        if (thread.isAlive()) {
            try {
                if (!thread.join(CLOSE_LIMIT)) {
                    throw new IllegalStateException("the log thread did not stop within " + CLOSE_LIMIT);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while closing the log", e);
            }
        }
        try (directory; writer) {
            // Only closes them: what was committed is synced.
        } catch (IOException e) {
            warnings.accept("closing the log failed; everything acknowledged had been synced before: " + e);
        }
    }
}
