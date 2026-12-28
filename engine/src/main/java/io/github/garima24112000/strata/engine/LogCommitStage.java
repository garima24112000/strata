package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.Directory;
import io.github.garima24112000.strata.storage.LogPosition;
import io.github.garima24112000.strata.storage.LogRecord;
import io.github.garima24112000.strata.storage.LogWriter;
import io.github.garima24112000.strata.storage.TableStore;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.stream.Stream;

/**
 * The commit stage that writes the log (ADR-004, sections 4 to 7).
 *
 * <p>The log thread takes what is queued as a batch and writes it. What arrives meanwhile is the next batch, so batches grow
 * with the load and nobody waits for a timer.
 * <ul>
 *   <li>{@link LogLevel#ALWAYS}: it also syncs the batch, and only then reports its last seq.
 *   <li>{@link LogLevel#EVERYSEC}: it reports after the write, and the sync thread syncs about once a second. A gate keeps the
 *       acknowledged writes that are not synced below a number of bytes, and stops acknowledging when the oldest is too old.
 * </ul>
 * With memtables, a {@link Flusher} has threads of its own; it hears of every sync, and its failure is one of this stage. When too many
 * memtables wait for it, the log thread writes nothing more until one is installed (ADR-011, section 1).
 * <p>A third thread only watches, because the other two may be stuck in a call to a disk that does not answer.
 *
 * <p>The first failure of anything is final. The whole batch fails, also records of it that were written; nothing is
 * tried again, and nothing more is written or reported until a restart.
 *
 * <p>An interrupt would close the log's file, so the threads are never interrupted: they stop by a flag.
 */
final class LogCommitStage implements CommitStage {
    /** A larger record is a batch of its own. */
    private static final long BATCH_BYTES = 4L << 20;
    private static final long UNTIL_SIGNALLED = Long.MAX_VALUE;
    /** It never waits for the disk. */
    private static final Duration WATCH_ENDS_WITHIN = Duration.ofSeconds(1);

    private final LogWriter writer;
    private final TableStore tables;
    private final Directory directory;
    private final LogLimits limits;
    private final boolean everysec;
    private final LogClock clock;
    private final Consumer<String> warnings;
    /** Null if no tables are written. */
    private final Flusher flusher;
    private final Thread logThread = Thread.ofPlatform().name("strata-log-writer").daemon(true).unstarted(this::write);
    private final Thread syncThread = Thread.ofPlatform().name("strata-log-sync").daemon(true).unstarted(this::sync);
    private final Thread watchThread = Thread.ofPlatform().name("strata-log-watch").daemon(true).unstarted(this::watch);
    private final ConcurrentLinkedQueue<CommitRecord> queue = new ConcurrentLinkedQueue<>();
    private volatile CommitListener listener;
    private volatile boolean closing;
    /** Set only with {@link #lock} held. */
    private volatile boolean failed;
    /** Executor thread only. */
    private long lastSubmitted;
    /** Log thread only. */
    private boolean warnedHalfFull;

    /** Guards everything below and orders the reports. Never held during a disk call. */
    private final ReentrantLock lock = new ReentrantLock();
    /** A gate may be open, the one for unsynced bytes or the one for flushes, or the log has failed. */
    private final Condition gate = lock.newCondition();
    /** A sync may be due earlier than the sync thread thinks, or there is nothing more to sync. */
    private final Condition syncDue = lock.newCondition();
    private final Condition watchEnds = lock.newCondition();
    private final UnsyncedWrites unsynced;
    private boolean syncWanted;
    private boolean writingEnded;
    private boolean watchEnded;
    /** Whether the log thread is making disk calls for a batch, and since when. */
    private boolean writing;
    private long writingSince;
    private final Stall diskStall = new Stall();
    /** Whether the log thread waits for a flush, and since when. */
    private boolean awaitingFlush;
    private long awaitingFlushSince;
    private final Stall flushStall = new Stall();
    /** At the last commit, with the files deleted since the start: a flush deletes more at any time. */
    private long bytesWithDeleted;
    private int segmentsWithDeleted;

    /**
     * @param directory closed, and so unlocked, by {@link #close}
     * @param flusher started and stopped with this stage; null if no tables are written
     */
    LogCommitStage(LogWriter writer, TableStore tables, Directory directory, LogLimits limits, LogClock clock, Consumer<String> warnings, Flusher flusher) {
        this.writer = writer;
        this.tables = tables;
        this.directory = directory;
        this.limits = limits;
        this.everysec = limits.level() == LogLevel.EVERYSEC;
        this.clock = clock;
        this.warnings = warnings;
        this.flusher = flusher;
        this.lastSubmitted = writer.written().seq();
        this.unsynced = new UnsyncedWrites(writer.written());
        this.bytesWithDeleted = writer.bytesWithDeleted();
        this.segmentsWithDeleted = writer.segmentsWithDeleted();
    }

    @Override
    public void start(CommitListener listener) {
        if (this.listener != null) {
            throw new IllegalStateException("already started");
        }
        this.listener = listener;
        logThread.start();
        if (everysec) {
            syncThread.start();
        }
        watchThread.start();
        if (flusher != null) {
            // At always every committed write is synced, so a frozen memtable never waits (ADR-011, section 2).
            flusher.start(everysec ? writer.synced().seq() : Long.MAX_VALUE, this::syncSoon, e -> fail(0, "a flush", e),
                    () -> locked(gate::signalAll));
        }
    }

    /** A frozen memtable waits for the sync of its last write. */
    private void syncSoon() {
        locked(() -> {
            syncWanted = true;
            syncDue.signal();
        });
    }

    /** With {@link #lock} held: D has moved. */
    private void noteSynced(long now) {
        unsynced.synced(writer.synced(), now);
        if (flusher != null) {
            flusher.syncedThrough(writer.synced().seq());
        }
    }

    @Override
    public void submit(CommitRecord record) {
        if (record.seq() != lastSubmitted + 1) {
            throw new IllegalArgumentException("record seq " + record.seq() + " submitted; expected " + (lastSubmitted + 1));
        }
        lastSubmitted = record.seq();
        if (!failed) { // the executor has not heard of the failure yet; this record is behind it
            queue.add(record);
            LockSupport.unpark(logThread);
        }
    }

    // ---- the log thread

    private void write() {
        try {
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
                LogPosition through;
                try {
                    through = writeBatch();
                } catch (Throwable e) { // also a bug: the thread must not end without a report
                    fail(first.seq(), "writing the log", e);
                    return;
                }
                if (through == null || !report(through)) {
                    return;
                }
            }
        } finally {
            locked(() -> {
                writingEnded = true;
                syncDue.signal();
            });
        }
    }

    /**
     * Writes what is queued, up to the size of a batch or of a gate, and syncs it if its report has to wait for that. Returns null if
     * something has failed before anything was written.
     */
    private LogPosition writeBatch() throws IOException {
        long bytes = 0;
        boolean largerThanTheGate = false;
        CommitRecord next;
        while ((next = queue.peek()) != null) {
            LogRecord record = EffectCodec.toLog(next);
            long size = LogWriter.bytesOf(record);
            if (bytes == 0) {
                if (!awaitGates(size)) {
                    return null;
                }
                largerThanTheGate = size > limits.maxUnsyncedBytes();
            } else if (bytes + size > BATCH_BYTES || !fits(size) || awaitsFlush()) {
                break;
            }
            checkLimit(size);
            writer.append(record);
            queue.remove();
            bytes += size;
        }
        writer.flush();
        if (!everysec || largerThanTheGate) {
            writer.sync();
        }
        return writer.written();
    }

    /** Whether everything written and not synced stays within B with {@code size} bytes more. */
    private boolean fits(long size) {
        return !everysec || writer.appendedBytes() - writer.synced().bytes() + size <= limits.maxUnsyncedBytes();
    }

    /** Whether the oldest acknowledged write has been waiting for its sync for T_stop. */
    private boolean tooOld() {
        return unsynced.age(clock.nanoTime()) >= limits.stopAfter().toNanos();
    }

    /** Whether too many memtables wait to be written into tables. */
    private boolean awaitsFlush() {
        return flusher != null && flusher.isGateClosed();
    }

    /**
     * Waits until a record of this size may be written; false if something has failed. A record larger than B goes alone, when nothing
     * is unsynced, and is reported after its own sync.
     */
    private boolean awaitGates(long size) {
        lock.lock();
        try {
            while (!failed) {
                if (tooOld() || !fits(size) && writer.appendedBytes() != writer.synced().bytes()) {
                    awaitSync();
                } else if (awaitsFlush()) {
                    awaitFlush();
                } else {
                    writing = true;
                    writingSince = clock.nanoTime();
                    return true;
                }
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** With {@link #lock} held. The memtable that has to be written first asked for its sync when it was frozen. */
    private void awaitFlush() {
        awaitingFlush = true;
        awaitingFlushSince = clock.nanoTime();
        while (!failed && awaitsFlush()) {
            clock.await(gate, UNTIL_SIGNALLED);
        }
        flushStall.note(clock.nanoTime() - awaitingFlushSince);
        awaitingFlush = false;
    }

    private void awaitSync() {
        syncWanted = true;
        syncDue.signal();
        clock.await(gate, UNTIL_SIGNALLED);
    }

    /** Returns false if the log has failed: then these records are at or after the first one that failed. */
    private boolean report(LogPosition through) {
        lock.lock();
        try {
            noteStall();
            writing = false;
            // The write itself may have hung on a stalled disk until after T_stop.
            while (!failed && tooOld() && writer.synced().seq() < through.seq()) {
                awaitSync();
            }
            if (failed) {
                return false;
            }
            long now = clock.nanoTime();
            noteSynced(now); // this thread syncs too, when it starts a new file
            boolean first = unsynced.isEmpty();
            unsynced.acknowledged(through, now);
            bytesWithDeleted = writer.bytesWithDeleted();
            segmentsWithDeleted = writer.segmentsWithDeleted();
            if (first || moreThanHalf()) {
                syncDue.signal();
            }
            listener.committedThrough(through.seq());
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** The limit counts log files and tables together (ADR-011, section 9). */
    private void checkLimit(long size) throws IOException {
        long log = writer.logBytes() + size;
        long inTables = tables.writtenBytes();
        long after = log + inTables;
        if (after > limits.maxDiskBytes()) {
            throw new IOException("the data directory would grow to " + after + " bytes (" + log + " of log, " + inTables
                    + " of tables), above the limit of " + limits.maxDiskBytes() + " (--max-disk-bytes)");
        }
        if (!warnedHalfFull && after > limits.maxDiskBytes() / 2) {
            warnedHalfFull = true;
            warnings.accept("the data directory has reached half of its limit of " + limits.maxDiskBytes() + " bytes (--max-disk-bytes): "
                    + log + " of log, " + inTables + " of tables; at the limit the server accepts no more writes");
        }
    }

    // ---- the sync thread

    private void sync() {
        while (awaitDue()) {
            try {
                writer.syncWritten();
            } catch (Throwable e) {
                fail(0, "syncing the log", e);
                break;
            }
            locked(() -> {
                noteStall();
                noteSynced(clock.nanoTime());
                gate.signalAll();
            });
        }
        if (failed) {
            locked(() -> warnings.accept(unsynced.isEmpty() ? "everything acknowledged before the failure is synced"
                    : "the acknowledged writes from seq " + (unsynced.durableSeq() + 1) + " to " + unsynced.acknowledgedSeq()
                            + " are not known to be on the disk: a power failure can lose them"));
        }
    }

    /** Waits until a sync should start; false if there will be nothing more to sync. */
    private boolean awaitDue() {
        lock.lock();
        try {
            while (true) {
                long wait;
                if (writer.written().seq() == writer.synced().seq()) {
                    if (writingEnded) {
                        return false;
                    }
                    wait = UNTIL_SIGNALLED;
                } else if (syncWanted || closing || failed || moreThanHalf()) {
                    wait = 0;
                } else if (unsynced.isEmpty()) {
                    wait = UNTIL_SIGNALLED; // written but not reported yet
                } else {
                    wait = limits.syncAfter().toNanos() - unsynced.age(clock.nanoTime());
                }
                if (wait <= 0) {
                    syncWanted = false;
                    return true;
                }
                clock.await(syncDue, wait);
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean moreThanHalf() {
        return unsynced.bytes() > limits.maxUnsyncedBytes() / 2;
    }

    // ---- failure

    /** @param batch the first seq of the batch that failed, or 0 if it was a sync of what is already reported, or a flush */
    private void fail(long batch, String what, Throwable cause) {
        locked(() -> {
            writing = false;
            if (!failed) {
                failed = true;
                queue.clear();
                if (flusher != null) {
                    flusher.stop();
                }
                unsynced.synced(writer.synced(), clock.nanoTime());
                long seq = batch != 0 ? batch : unsynced.acknowledgedSeq() + 1;
                warnings.accept(what + " failed at seq " + seq + "; no writes are accepted until a restart: " + cause);
                listener.failedFrom(seq, cause);
            }
            gate.signalAll();
            syncDue.signal();
        });
    }

    // ---- the watching thread

    private void watch() {
        while (true) {
            List<String> lines;
            lock.lock();
            try {
                clock.await(watchEnds, limits.watchEvery().toNanos());
                if (watchEnded || failed) {
                    diskStall.on = false;
                    flushStall.on = false;
                    return;
                }
                lines = Stream.of(lookAtTheDisk(), lookAtTheFlushes()).filter(Objects::nonNull).toList();
            } finally {
                lock.unlock();
            }
            lines.forEach(warnings);
        }
    }

    /** How long the disk has kept the log waiting. */
    private long waited(long now) {
        return Math.max(unsynced.age(now), writing ? now - writingSince : 0);
    }

    /** Before anything that ends a wait, so that the longest one is not missed between two looks. */
    private void noteStall() {
        diskStall.note(waited(clock.nanoTime()));
    }

    /** Something that writes wait for. Used with {@link #lock} held. */
    private final class Stall {
        /** Whether it has lasted so long that the server warns. */
        private boolean on;
        private long longest;
        private long lastWarning;

        private void note(long waited) {
            longest = Math.max(longest, waited);
        }

        /** Returns the line to log, or null: {@code over} once it has ended, {@code lasts} when it begins and from time to time. */
        private String look(long now, long waited, LongFunction<String> over, LongFunction<String> lasts) {
            if (waited < limits.warnAfter().toNanos()) {
                long was = longest;
                longest = 0;
                if (!on) {
                    return null;
                }
                on = false;
                return over.apply(millis(was));
            }
            note(waited);
            if (on && now - lastWarning < limits.warnAgainAfter().toNanos()) {
                return null;
            }
            on = true;
            lastWarning = now;
            return lasts.apply(millis(waited));
        }
    }

    private String lookAtTheDisk() {
        long now = clock.nanoTime();
        return diskStall.look(now, waited(now),
                longest -> "the log's disk has caught up; the longest wait was " + longest + " ms",
                waited -> "the log's disk is not keeping up: it has kept the log waiting for " + waited + " ms; the oldest acknowledged"
                        + " write that is not synced is " + millis(unsynced.age(now)) + " ms old, " + unsynced.bytes()
                        + " acknowledged bytes are not synced, and everything up to seq " + unsynced.durableSeq() + " is synced"
                        + (everysec ? ". From " + limits.stopAfter().toMillis() + " ms on, writes wait" : ". Writes wait"));
    }

    private String lookAtTheFlushes() {
        long now = clock.nanoTime();
        return flushStall.look(now, awaitingFlush ? now - awaitingFlushSince : 0,
                longest -> "the flushes have caught up; writes waited for at most " + longest + " ms",
                waited -> "the flushes are not keeping up: writes have waited for " + waited + " ms until a memtable is in a table; "
                        + flusher.frozen() + " are waiting, and everything up to seq " + tables.checkpoint() + " is in tables. Reads go on");
    }

    private static long millis(long nanos) {
        return nanos / 1_000_000;
    }

    // ---- everything else

    @Override
    public LogInfo logInfo() {
        lock.lock();
        try {
            long now = clock.nanoTime();
            return new LogInfo(limits.level(), unsynced.durableSeq(), unsynced.bytes(),
                    unsynced.maxBytes(), millis(unsynced.age(now)), millis(unsynced.maxAge(now)), diskStall.on,
                    bytesWithDeleted - writer.deletedBytes(), segmentsWithDeleted - writer.deletedSegments(),
                    tables.checkpoint(), tables.tables(), tables.tableBytes(), flusher == null ? 0 : flusher.frozen(), flushStall.on);
        } finally {
            lock.unlock();
        }
    }

    /** Whether the log thread waits at a gate (tests). */
    boolean isGateClosed() {
        lock.lock();
        try {
            return lock.hasWaiters(gate);
        } finally {
            lock.unlock();
        }
    }

    private void locked(Runnable action) {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Everything submitted is written and synced when this returns, unless the log has failed. A disk that does not answer in
     * time is such a failure.
     */
    @Override
    public void close() {
        long deadline = System.nanoTime() + limits.closeWithin().toNanos();
        closing = true;
        if (flusher != null) {
            flusher.stop(); // what is not installed yet stays in the log, and the next start replays it
        }
        LockSupport.unpark(logThread);
        locked(() -> {
            syncDue.signal();
            gate.signalAll(); // the one for flushes is open now
        });
        boolean finished;
        try {
            finished = join(logThread, deadline) && join(syncThread, deadline) && joinFlusher(deadline);
            if (!finished) {
                giveUp();
            }
        } finally {
            locked(() -> {
                watchEnded = true;
                watchEnds.signal();
            });
        }
        join(watchThread, System.nanoTime() + WATCH_ENDS_WITHIN.toNanos());
        if (!finished) {
            return; // a thread is still in a call to the disk: the end of the process closes the files and frees the directory
        }
        try (directory; writer) {
            // Only closes them: what was committed is synced.
        } catch (IOException e) {
            warnings.accept("closing the log failed; everything acknowledged had been synced before: " + e);
        }
    }

    /** The writes that are left fail, so that whoever waits for them is told. */
    private void giveUp() {
        locked(() -> {
            String line = "the log's disk did not answer within " + limits.closeWithin().toMillis() + " ms while the server was stopping";
            unsynced.synced(writer.synced(), clock.nanoTime());
            if (!failed && !writingEnded) {
                failed = true;
                long seq = unsynced.acknowledgedSeq() + 1;
                line += "; the outcome of the writes from seq " + seq + " on is unknown";
                listener.failedFrom(seq, new IOException("the disk did not answer while the server was stopping"));
            }
            if (!unsynced.isEmpty()) {
                line += "; the acknowledged writes from seq " + (unsynced.durableSeq() + 1) + " to " + unsynced.acknowledgedSeq()
                        + " are written but not known to be on the disk: a power failure can lose them";
            }
            warnings.accept(line);
            gate.signalAll();
        });
    }

    private boolean joinFlusher(long deadline) {
        try {
            return flusher == null || flusher.join(deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while closing the log", e);
        }
    }

    /** For tests; null if no tables are written. */
    Flusher flusher() {
        return flusher;
    }

    /** Returns false if the thread is still running at the deadline. */
    private static boolean join(Thread thread, long deadline) {
        if (!thread.isAlive()) {
            return true;
        }
        try {
            return thread.join(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while closing the log", e);
        }
    }
}
