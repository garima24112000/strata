package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.ListedTable;
import io.github.garima24112000.strata.storage.LogWriter;
import io.github.garima24112000.strata.storage.TableStore;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Writes frozen memtables into tables on background threads, and installs the tables in the order of their seqs (ADR-011, sections 1, 5
 * and 6). The thread that has installed also deletes the log files that are no longer needed.
 *
 * <ul>
 *   <li>T-1: a table is begun only when all its writes are synced in the log ({@link #syncedThrough}).
 *   <li>T-3: a finished table waits until all earlier ones are finished. Whichever thread finishes the missing one installs all that are
 *       ready, in one manifest. No thread waits with a table.
 *   <li>The gate: when the active memtable is full and as many frozen ones wait as may, the log writes nothing more ({@link #isGateClosed}).
 *   <li>The first failure is final. It is reported to the commit stage, and nothing begins after it.
 * </ul>
 *
 * <p>The commit stage calls this class with its own lock held, so nothing here calls the stage with {@link #lock} held. Neither lock is
 * held during a disk call. The threads are never interrupted, because that would close their files.
 */
final class Flusher {
    /** A frozen memtable on its way into a table. */
    private static final class Flush {
        private final Memtable memtable;
        private boolean taken;
        /** Written and synced, with its name; not listed yet. */
        private ListedTable table;

        private Flush(Memtable memtable) {
            this.memtable = memtable;
        }
    }

    /** @param number of the table */
    private record Taken(Flush flush, long number) {
    }

    private final TableStore tables;
    private final LogWriter log;
    private final List<Thread> threads = new ArrayList<>();
    private Runnable askForSync;
    private Consumer<Throwable> onFailure;
    private Runnable onGateOpened;
    private final int maxFrozen;

    private final ReentrantLock lock = new ReentrantLock();
    /** Anything below has changed. */
    private final Condition changed = lock.newCondition();
    /** The frozen memtables that are not installed, in the order of their seqs. */
    private final ArrayDeque<Flush> flushes = new ArrayDeque<>();
    /** D, as far as the commit stage has told it. */
    private long synced;
    private boolean installing;
    private int written;
    /** The active memtable is full and could not be frozen. Changed with {@link #lock} held. */
    private volatile boolean gateClosed;
    private volatile boolean stopped;

    /** @param log shortened after each install */
    Flusher(TableStore tables, LogWriter log, int threads, int maxFrozen) {
        this.tables = tables;
        this.log = log;
        this.maxFrozen = maxFrozen;
        for (int i = 1; i <= threads; i++) {
            this.threads.add(Thread.ofPlatform().name("strata-flush-" + i).daemon(true).unstarted(this::run));
        }
    }

    /**
     * @param synced D at the start; {@link Long#MAX_VALUE} at the level {@code always}, where every committed write is synced
     * @param askForSync called when a memtable waits for D
     * @param onFailure gets the first failure
     * @param onGateOpened called after an install that opened the gate
     */
    void start(long synced, Runnable askForSync, Consumer<Throwable> onFailure, Runnable onGateOpened) {
        this.onGateOpened = onGateOpened;
        this.askForSync = askForSync;
        this.onFailure = onFailure;
        syncedThrough(synced);
        threads.forEach(Thread::start);
        if (locked(() -> !flushes.isEmpty() && flushes.getLast().memtable.lastSeq() > this.synced)) {
            askForSync.run();
        }
    }

    /** Takes over a frozen memtable, the one behind the last. Executor thread, or the start before it. Never waits for the disk. */
    void add(Memtable frozen) {
        boolean waits = locked(() -> {
            flushes.addLast(new Flush(frozen));
            changed.signalAll();
            return frozen.lastSeq() > synced;
        });
        if (waits && askForSync != null) {
            askForSync.run();
        }
    }

    /**
     * Whether one more frozen memtable may wait. Asked by the executor when the active one is full; if not, the gate closes until one is
     * installed.
     */
    boolean hasRoom() {
        return locked(() -> {
            boolean room = flushes.size() < maxFrozen;
            gateClosed = !room && !stopped;
            return room;
        });
    }

    /** Whether the log must not write now. Never after a failure or a stop, because nothing would open it then. Any thread. */
    boolean isGateClosed() {
        return gateClosed;
    }

    /** Every write up to {@code seq} is synced in the log. */
    void syncedThrough(long seq) {
        locked(() -> {
            synced = Math.max(synced, seq);
            changed.signalAll();
            return null;
        });
    }

    /** Nothing is begun any more, and a running flush ends before its next step. */
    void stop() {
        locked(() -> {
            stopped = true;
            gateClosed = false;
            changed.signalAll();
            return null;
        });
    }

    /** Waits for the threads to end after {@link #stop}. Returns false if one is still in a call to the disk at the deadline. */
    boolean join(long deadline) throws InterruptedException {
        for (Thread thread : threads) {
            if (thread.isAlive() && !thread.join(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())))) {
                return false;
            }
        }
        return true;
    }

    private void run() {
        try {
            while (flushNext()) {
                // Nothing of the last memtable is held here while the thread waits for the next one.
            }
        } catch (Throwable e) { // also a bug: a thread must not end without a report
            stop();
            onFailure.accept(e);
        }
    }

    /** Returns false once it was stopped. */
    private boolean flushNext() throws IOException {
        Taken next = take();
        if (next == null) {
            return false;
        }
        ListedTable table = tables.write(next.number(), new MemtableContent(next.flush().memtable), () -> stopped);
        if (table == null) {
            return false;
        }
        finished(next.flush(), table);
        return true;
    }

    /** The oldest memtable that no thread has, once it may be written. Null if there will be none. */
    private Taken take() {
        return locked(() -> {
            while (!stopped) {
                Flush next = takeable();
                if (next != null) {
                    next.taken = true;
                    return new Taken(next, tables.newNumber());
                }
                changed.awaitUninterruptibly();
            }
            return null;
        });
    }

    private Flush takeable() {
        for (Flush flush : flushes) {
            if (!flush.taken) {
                return flush.memtable.lastSeq() <= synced ? flush : null; // those behind it have higher seqs
            }
        }
        return null;
    }

    /**
     * The table is on the disk with its name. Installs it, if no earlier one is missing, and those behind it that are ready too. Then
     * deletes the log files that hold nothing else.
     */
    private void finished(Flush flush, ListedTable table) throws IOException {
        List<Flush> ready = locked(() -> {
            flush.table = table;
            written++;
            changed.signalAll();
            return nextToInstall();
        });
        while (!ready.isEmpty()) {
            install(ready);
            int installed = ready.size();
            boolean opened = locked(() -> { // the memtables may go; nobody else installs yet
                for (int i = 0; i < installed; i++) {
                    flushes.removeFirst();
                }
                changed.signalAll();
                boolean wasClosed = gateClosed;
                gateClosed = false;
                return wasClosed;
            });
            if (opened) {
                onGateOpened.run();
            }
            log.deleteThrough(tables.checkpoint(), () -> stopped);
            ready = locked(() -> {
                installing = false;
                changed.signalAll();
                return nextToInstall();
            });
        }
    }

    /** All from the oldest one up to the first without a table; none if another thread is installing, which looks again afterwards. */
    private List<Flush> nextToInstall() {
        List<Flush> ready = new ArrayList<>();
        if (installing || stopped) {
            return ready;
        }
        for (Flush flush : flushes) {
            if (flush.table == null) {
                break;
            }
            ready.add(flush);
        }
        installing = !ready.isEmpty();
        return ready;
    }

    private void install(List<Flush> ready) throws IOException {
        long clockFloor = 0;
        for (Flush flush : ready) {
            clockFloor = Math.max(clockFloor, flush.memtable.expiryTime());
        }
        tables.install(ready.stream().map(flush -> flush.table).toList(), ready.getLast().memtable.lastTime(), clockFloor);
    }

    /** What the memtables are charged that are not installed. */
    long charge() {
        return locked(() -> flushes.stream().mapToLong(flush -> flush.memtable.charge()).sum());
    }

    /** How many frozen memtables are not installed. */
    int frozen() {
        return locked(flushes::size);
    }

    private interface Action<T> {
        T run();
    }

    private <T> T locked(Action<T> action) {
        lock.lock();
        try {
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    // ---- tests

    /** Waits until {@code condition} holds; it is asked with the lock held, after each change. A test's own time limit ends the wait. */
    void await(Predicate<Flusher> condition) throws InterruptedException {
        lock.lock();
        try {
            while (!condition.test(this)) {
                changed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Whether no memtable can be taken, no table is being written and nothing is being installed. */
    boolean isIdle() {
        return !installing && takeable() == null && flushes.stream().noneMatch(flush -> flush.taken && flush.table == null);
    }

    boolean isInstalling() {
        return installing;
    }

    /** How many tables have been written and synced, installed or not. */
    int written() {
        return written;
    }

    /** As {@link #frozen}, inside {@link #await}. */
    int waiting() {
        return flushes.size();
    }

    boolean isStopped() {
        return stopped;
    }

    TableStore tables() {
        return tables;
    }
}
