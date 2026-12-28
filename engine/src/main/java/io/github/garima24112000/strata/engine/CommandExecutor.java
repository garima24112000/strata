package io.github.garima24112000.strata.engine;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The executor: one platform thread that owns all store state and executes commands in arrival
 * order (ADR-002, section 1; ADR-003).
 *
 * <p>State, all owned by the executor thread: the committed map, the pending log, the overlay, L
 * (last assigned seq), C (commit point), F (failure point) and every session's reply gate. Other
 * threads reach it only through two inboxes:
 * <ul>
 *   <li>the command inbox: {@link #submit} and {@link #call}, in arrival order;
 *   <li>the control inbox: the commit stage's reports. Progress is coalesced into one value; a
 *       failure has its own field, set once (ADR-003, section 6).
 * </ul>
 * The executor reads the control inbox after taking each item from the command inbox and before
 * running it, so a task submitted with {@code call} sees every report posted before it.
 *
 * <p>Time (ADR-009, section 1): the executor reads its clock once per command, before executing it,
 * and keeps a floor so its time never decreases. Expired entries are absent to every command; they
 * are removed lazily by the commands that find them and actively by slices of random samples of the
 * volatile set, under ADR-009's removal rule (sections 3a and 4). When keys with an expiry exist, the
 * idle executor parks with a time limit so that it can run slices; the park still ends only when the
 * wake-up flag is set or the deadline passes.
 *
 * <p>The executor never waits for anything but its inboxes. A broken commit-stage contract, or any
 * unexpected exception, stops it for good and is passed to the fatal handler: the server must stop
 * rather than release a wrong reply.
 */
public final class CommandExecutor implements AutoCloseable {
    private static final long NONE = 0;
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(10);
    /** The inbox's last item at shutdown: everything before it has been executed when it is taken. */
    private static final Object DRAIN = new Object();

    // Error texts (ADR-003, section 2). F is filled in.
    static final String UNCERTAIN_WRITE = "UNCERTAIN persistence failed at seq %d; the outcome of this write is unknown";
    static final String UNCERTAIN_DEPENDENT = "UNCERTAIN persistence failed at seq %d; this reply depended on a write at or after it";
    static final String READ_ONLY = "READONLY persistence failed at seq %d; no writes are accepted until restart";
    static final String INVALID_EXPIRE = "ERR invalid expire time in '%s' command";
    static final String NOT_AN_INTEGER = "ERR value is not an integer or out of range";
    static final String OVERFLOW = "ERR increment or decrement would overflow";
    static final String WRONG_TYPE = "WRONGTYPE Operation against a key holding the wrong kind of value";
    /** A clock reading this far below the floor is logged as a backwards jump (ADR-009, section 1). */
    static final long JUMP_MILLIS = 1000;

    private final CommitStage stage;
    private final Consumer<Throwable> onFatal;
    private final ExecutorSettings settings;
    private final Clock clock;
    private final Thread thread = Thread.ofPlatform().name("strata-executor").daemon(true).unstarted(this::run);
    private final AtomicLong sessionIds = new AtomicLong();
    private final CompletableFuture<Throwable> fatal = new CompletableFuture<>();
    // Admission: submitters share the read lock, stopping takes the write lock, so once the
    // executor stops accepting no item can enter the inbox (journal, step 2.3).
    private final ReentrantReadWriteLock admission = new ReentrantReadWriteLock();
    private boolean accepting = true; // guarded by admission
    private final AtomicLong abandonedSubmissions = new AtomicLong();
    // Shutdown (ADR-002, section 6): see close().
    private final AtomicBoolean closeStarted = new AtomicBoolean();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private volatile boolean stageClosed;

    // Inboxes.
    private final ConcurrentLinkedQueue<Object> commandInbox = new ConcurrentLinkedQueue<>();
    private final AtomicLong reportedProgress = new AtomicLong();
    /**
     * Set before the executor thread is unparked. The thread parks only while it is clear: a ticket
     * callback that waits for a lock parks the thread too and can consume the unpark permit, so the
     * permit alone would lose a report or a submit (journal, step 2.4).
     */
    private final java.util.concurrent.atomic.AtomicBoolean wakeRequested = new java.util.concurrent.atomic.AtomicBoolean();
    private final AtomicReference<FailureReport> reportedFailure = new AtomicReference<>();
    private final AtomicReference<String> reportedViolation = new AtomicReference<>();

    // Store state: executor thread only.
    private final CommittedStore committed;
    /** The committed changes that are in no table yet (ADR-011, section 1), or null if none are kept. */
    private final Memtables memtables;
    private final ArrayDeque<CommitRecord> pendingLog = new ArrayDeque<>();
    /** The ticket of each write in the pending log, in the same order. */
    private final ArrayDeque<Ticket> pendingTickets = new ArrayDeque<>();
    private final Map<Key, PendingValue> overlay = new HashMap<>();
    private final PriorityQueue<Waiting> waiting = new PriorityQueue<>(Comparator.comparingLong(Waiting::dependency));
    private long lastAssigned;
    private long commitPoint;
    private long failurePoint = NONE;
    /**
     * The keys in the state after every write executed so far, for {@code DBSIZE}: committed entries, expired
     * ones not yet removed included, as the pending writes leave them. A commit does not change it.
     */
    private long keys;
    /** Commands executed, requests refused without being executed not counted (for {@code INFO}). */
    private long commandsProcessed;
    /** Slots in every session's gate, held or not yet released. */
    private long heldSlots;

    // Time and expiry (ADR-009): executor thread only.
    /** The executor's time: the floor of every clock reading so far (clocks are never negative). */
    private long now;
    /** The last raw reading and when it was taken (System.nanoTime), to log forward jumps. */
    private long lastRaw = Long.MIN_VALUE;
    private long lastRawNanos;
    /** Whether the clock is behind the floor by more than JUMP_MILLIS (logged once per jump). */
    private boolean clockBehind;
    private final SplittableRandom random;
    /** Commands executed since the last slice, while the volatile set is not empty. */
    private int commandsSinceSlice;
    private int lastSliceExamined;
    private int lastSliceRemoved;
    /** Whether the last slice removed a key; true before the first, so it comes after sliceInterval commands. */
    private boolean lastSliceRemovedAny = true;
    /**
     * The last slice removed nothing and found at least one expired entry it may not remove: no
     * slice runs until the commit point moves or a failure is applied (ADR-009, section 4).
     */
    private boolean slicesBlocked;
    /**
     * When the idle executor runs its next slice (System.nanoTime): the idle tick after the last
     * slice. Kept across wake-ups, so frequent wake-ups (calls, a trickle of commands) cannot keep
     * postponing it.
     */
    private long nextIdleSliceNanos;
    private long slices;
    private long examined;
    private long removedBySlices;
    private long blockedSamples;
    private long lazilyRemoved;
    /** Slices run since the inbox was last checked, and the most ever (ADR-009, section 4: at most 1). */
    private int slicesSinceInboxCheck;
    private int mostSlicesBetweenInboxChecks;
    private final StoreView view = new View();

    private final CommitListener listener = new CommitListener() {
        @Override
        public void committedThrough(long seq) {
            reportedProgress.accumulateAndGet(seq, Math::max);
            wake();
        }

        @Override
        public void failedFrom(long seq, Throwable cause) {
            FailureReport report = new FailureReport(seq, cause);
            if (!reportedFailure.compareAndSet(null, report)) {
                reportedViolation.compareAndSet(null, "a second failure was reported (from seq " + seq + ")");
            }
            wake();
        }
    };

    /**
     * @param stage where writes are committed; the executor starts it and closes it (in {@link #close})
     * @param onFatal called once, on the executor thread, if the executor stops because of a bug or
     *     a broken commit-stage contract
     */
    public CommandExecutor(CommitStage stage, Consumer<Throwable> onFatal) {
        this(stage, onFatal, ExecutorSettings.defaults());
    }

    /** As {@link #CommandExecutor(CommitStage, Consumer)}, with a clock and expiry settings (ADR-009). */
    public CommandExecutor(CommitStage stage, Consumer<Throwable> onFatal, ExecutorSettings settings) {
        this(stage, onFatal, settings, StartState.empty());
    }

    /**
     * As {@link #CommandExecutor(CommitStage, Consumer, ExecutorSettings)}, starting from {@code start}
     * (ADR-010, section 9). The executor owns its store from then on. The stage must expect the
     * record after {@code start.lastSeq()} first.
     */
    public CommandExecutor(CommitStage stage, Consumer<Throwable> onFatal, ExecutorSettings settings, StartState start) {
        this.stage = Objects.requireNonNull(stage, "stage");
        this.onFatal = Objects.requireNonNull(onFatal, "onFatal");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = settings.clock();
        this.random = new SplittableRandom(settings.seed());
        this.nextIdleSliceNanos = System.nanoTime() + settings.idleTick().toNanos();
        this.committed = start.store();
        this.memtables = start.memtables();
        this.keys = committed.size();
        this.lastAssigned = start.lastSeq();
        this.commitPoint = start.lastSeq();
        this.reportedProgress.set(start.lastSeq()); // a failure at the first new seq is lastSeq + 1
        this.now = start.lastTime(); // the floor: times never decrease across a restart (E-4)
    }

    /** Starts the commit stage and the executor thread. */
    public void start() {
        stage.start(listener);
        thread.start();
    }

    /** A new session whose released replies are announced through {@code sink}. Any thread. */
    public Session openSession(ReplySink sink) {
        return new Session(sessionIds.incrementAndGet(), sink);
    }

    /**
     * Adds a command to the command inbox. Never waits for the executor; any thread.
     *
     * <p>A submit that returns normally is executed, unless the executor dies first: then it is
     * counted in {@link #abandonedSubmissions()} before {@link #fatalError()} completes.
     *
     * @throws IllegalStateException if the executor is closed or has died
     */
    public void submit(Session session, Command command) {
        submit(session, command, Ticket.NONE);
    }

    /**
     * As {@link #submit(Session, Command)}, reporting the command's progress to {@code ticket}
     * (ADR-002, section 4). If this throws, the ticket was not accepted and gets no call.
     */
    public void submit(Session session, Command command, Ticket ticket) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(ticket, "ticket");
        enqueue(new Submission(session, command, ticket));
    }

    /**
     * Runs {@code task} on the executor thread, after every command submitted before it, and gives
     * back its result. The view is valid only during the task. A task that throws completes the
     * future exceptionally; the executor carries on. The future always completes: if the executor
     * dies or is closed before running the task, it completes with an {@link IllegalStateException}.
     *
     * @throws IllegalStateException if the executor is closed or has died
     */
    public <T> CompletableFuture<T> call(Function<StoreView, T> task) {
        Call<T> call = new Call<>(Objects.requireNonNull(task, "task"), new CompletableFuture<>());
        enqueue(call);
        return call.result;
    }

    /**
     * Runs {@code n} active-expiry slices now, on the executor thread after everything submitted
     * before, after one clock reading (as an idle slice does), and returns each slice's counts.
     * For tests and the manual server's {@code expire} command (ADR-009, section 4). A slice runs
     * even when slices are blocked, so that the blocked case can be observed.
     */
    public CompletableFuture<List<StoreView.Slice>> expireSlices(int n) {
        return call(v -> {
            readClock();
            List<StoreView.Slice> done = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                done.add(slice(false));
            }
            return done;
        });
    }

    /** As {@link #call}, with the memtables too; null if none are kept. For tests. */
    <T> CompletableFuture<T> callWithMemtables(BiFunction<StoreView, Memtables, T> task) {
        return call(v -> task.apply(v, memtables));
    }

    /**
     * The submits that were accepted but never executed because the executor died (or was closed
     * before it started). Final once {@link #fatalError()} has completed or {@link #close()} returned.
     */
    public long abandonedSubmissions() {
        return abandonedSubmissions.get();
    }

    /** Completes with the cause if the executor stopped because of a bug or a broken contract. */
    public CompletableFuture<Throwable> fatalError() {
        return fatal;
    }

    /** {@link #close(Duration)} with a 10 s limit. */
    @Override
    public void close() {
        close(CLOSE_LIMIT);
    }

    /**
     * Shuts the executor and its commit stage down, in the only safe order (ADR-002, section 6):
     * <ol>
     *   <li>stop admission: a later {@code submit} or {@code call} throws;
     *   <li>execute everything admitted before this call, while the executor keeps running;
     *   <li>close the commit stage, which commits or fails everything submitted, while the executor
     *       keeps applying its reports (so held replies are released and credits returned);
     *   <li>check that the pending log and every reply gate are empty, and only then stop. If they
     *       are not, the stage broke its contract: the executor stops as for any fatal error.
     * </ol>
     * The steps are not separate methods, so a caller cannot run them in the wrong order. A second
     * call waits for the first to finish. If the executor has died, the stage is still closed.
     *
     * @throws IllegalStateException if the executor does not stop within {@code limit}
     */
    public void close(Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        if (!closeStarted.compareAndSet(false, true)) {
            join(deadline, limit);
            return;
        }
        stopAccepting(DRAIN);
        if (thread.getState() == Thread.State.NEW) {
            // Never started: nothing will run what is queued, and the stage was never started.
            settle(new IllegalStateException("the executor was closed before it started"));
            return;
        }
        wake();
        // Step 2: everything admitted has executed (or the executor died).
        awaitEither(drained, fatal, deadline, limit);
        // Step 3: the executor is still running and applies whatever the stage reports now.
        try {
            stage.close();
        } finally {
            stageClosed = true;
            wake();
        }
        // Step 4: the executor applies the last reports, checks, and stops.
        join(deadline, limit);
    }

    private void join(long deadline, Duration limit) {
        if (thread.getState() == Thread.State.NEW) {
            return;
        }
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !thread.join(Duration.ofNanos(remaining))) {
                throw new IllegalStateException("executor did not stop within " + limit);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while closing the executor", e);
        }
    }

    private static void awaitEither(CompletableFuture<?> a, CompletableFuture<?> b, long deadline, Duration limit) {
        try {
            CompletableFuture.anyOf(a, b).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while closing the executor", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("unexpected failure while closing the executor", e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("executor did not execute what was admitted within " + limit, e);
        }
    }

    private void enqueue(Object item) {
        Lock shared = admission.readLock();
        shared.lock();
        try {
            if (!accepting) {
                throw new IllegalStateException("the executor is stopped");
            }
            commandInbox.add(item);
        } finally {
            shared.unlock();
        }
        wake();
    }

    /**
     * Stops admission; if it was still open, adds {@code last} (if any) as the inbox's final item.
     * After this returns, no other item can enter the inbox.
     */
    private boolean stopAccepting(Object last) {
        Lock exclusive = admission.writeLock();
        exclusive.lock();
        try {
            if (!accepting) {
                return false;
            }
            accepting = false;
            if (last != null) {
                commandInbox.add(last);
            }
            return true;
        } finally {
            exclusive.unlock();
        }
    }

    /**
     * Empties the inbox once admission is stopped and nothing will run it: calls fail with
     * {@code cause} as the reason, submits are counted as abandoned. Returns the submits counted.
     */
    private long settle(Throwable cause) {
        long lost = 0;
        Object item;
        while ((item = commandInbox.poll()) != null) {
            if (item instanceof Call<?> c) {
                c.result.completeExceptionally(new IllegalStateException("the executor stopped", cause));
            } else if (item instanceof Submission s) {
                lost++;
                abandon(s.ticket());
            }
        }
        abandonedSubmissions.addAndGet(lost);
        return lost;
    }

    private void wake() {
        wakeRequested.set(true);
        LockSupport.unpark(thread);
    }

    // ---- executor thread

    private void run() {
        Object item = null;
        try {
            while (true) {
                wakeRequested.set(false); // cleared before looking: a later wake-up sets it again
                item = commandInbox.poll();
                slicesSinceInboxCheck = 0;
                // Read before the control inbox: once the stage is closed, all its reports are there.
                boolean stageDone = stageClosed;
                processControl();
                stopIfACallbackFailed();
                if (item == null) {
                    if (stageDone) {
                        checkStoppedCleanly();
                        return;
                    }
                    idle();
                } else if (item == DRAIN) {
                    drained.complete(null); // keep running: the stage's last reports are still to come
                } else if (item instanceof Submission s) {
                    ticketTaken(s.ticket());
                    readClock(); // one reading per command (ADR-009, section 1)
                    execute(s.session(), s.command(), s.ticket());
                    afterCommand();
                } else {
                    ((Call<?>) item).runOn(view);
                }
                item = null;
                stopIfACallbackFailed();
            }
        } catch (Throwable t) {
            // The item in hand (taken from the inbox, not finished) is settled with the rest.
            die(t, item);
        }
    }

    /**
     * Nothing to do. Without keys that can expire (or while slices are blocked), park until woken,
     * as always. Otherwise either run one slice now (the last one removed more than 25%: back to
     * back, the inboxes are checked between slices by the caller's loop) or park until woken or the
     * idle tick passes, then read the clock and run one slice. Every park ends only when the wake-up flag is set or the
     * deadline passes: the permit alone is never trusted (journal, step 2.4; ADR-009, section 4).
     */
    private void idle() {
        if (committed.volatileCount() == 0 || slicesBlocked) {
            while (!wakeRequested.get()) {
                LockSupport.park(this);
            }
            return;
        }
        if (lastSliceRemoved * 4 > lastSliceExamined) {
            // Back to back, at the time of the last reading: an older time only makes removal more
            // cautious, and the next tick's slice reads the clock again.
            slice(true);
            return;
        }
        long deadline = nextIdleSliceNanos;
        while (!wakeRequested.get()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                readClock();
                slice(true);
                return;
            }
            LockSupport.parkNanos(this, remaining);
        }
    }

    /** Under load: a slice every sliceInterval commands while the last one removed a key, else every probeInterval. */
    private void afterCommand() {
        if (committed.volatileCount() == 0 || slicesBlocked) {
            return;
        }
        commandsSinceSlice++;
        if (commandsSinceSlice >= settings.sliceInterval()
                && (lastSliceRemovedAny || commandsSinceSlice >= settings.probeInterval())) {
            slice(true);
        }
    }

    /**
     * One slice (ADR-009, section 4): sliceSize random samples of the volatile set; each expired
     * sample is removed if the removal rule allows it, else counted as blocked.
     */
    private StoreView.Slice slice(boolean scheduled) {
        commandsSinceSlice = 0;
        nextIdleSliceNanos = System.nanoTime() + settings.idleTick().toNanos();
        if (scheduled) {
            slicesSinceInboxCheck++;
            mostSlicesBetweenInboxChecks = Math.max(mostSlicesBetweenInboxChecks, slicesSinceInboxCheck);
        }
        int seen = 0;
        int removed = 0;
        int blocked = 0;
        for (int i = 0; i < settings.sliceSize() && committed.volatileCount() > 0; i++) {
            CommittedStore.VolatileKey e = committed.sample(random);
            seen++;
            if (now > e.at()) {
                if (removable(e.key(), e.at())) {
                    removeExpired(e.key());
                    removed++;
                } else {
                    blocked++;
                }
            }
        }
        lastSliceExamined = seen;
        lastSliceRemoved = removed;
        lastSliceRemovedAny = removed > 0;
        slicesBlocked = removed == 0 && blocked > 0;
        slices++;
        examined += seen;
        removedBySlices += removed;
        blockedSamples += blocked;
        return new StoreView.Slice(seen, removed, blocked);
    }

    /**
     * ADR-009's removal rule on the leader (section 3a, E-2, E-5): an expired committed entry may be
     * removed only if its key has no overlay entry and every pending record was executed after its
     * expiry. Records not yet executed will have times of at least now, which is past the expiry.
     */
    private boolean removable(Key key, long at) {
        if (overlay.containsKey(key)) {
            return false;
        }
        CommitRecord head = pendingLog.peekFirst();
        return head == null || head.time() > at;
    }

    /** Removes an entry that {@link #removable} allows: it has no overlay entry, so it was counted. */
    private void removeExpired(Key key) {
        committed.removeExpired(key);
        keys--;
    }

    /** Reads the clock and moves the floor (ADR-009, section 1); logs jumps of more than 1 s. */
    private long readClock() {
        long raw = clock.millis();
        long nanos = System.nanoTime();
        if (lastRaw != Long.MIN_VALUE) {
            long wallAdvance = raw - lastRaw;
            long monotonicAdvance = (nanos - lastRawNanos) / 1_000_000;
            if (wallAdvance - monotonicAdvance > JUMP_MILLIS) {
                log("the clock jumped forwards by about " + (wallAdvance - monotonicAdvance)
                        + " ms: keys expiring within the jump expire at once");
            }
        }
        lastRaw = raw;
        lastRawNanos = nanos;
        if (raw >= now) {
            now = raw;
            clockBehind = false;
        } else if (now - raw > JUMP_MILLIS && !clockBehind) {
            clockBehind = true;
            log("the clock reads " + (now - raw) + " ms before the executor's time: time stands still until it catches up");
        }
        return now;
    }

    private void log(String message) {
        try {
            settings.log().accept(message);
        } catch (RuntimeException ignored) {
            // a log line is never worth stopping the executor for
        }
    }

    private void die(Throwable cause, Object inHand) {
        stopAccepting(null);
        if (inHand != null && inHand != DRAIN) {
            commandInbox.add(inHand); // admission is stopped: only settle() takes it from here
        }
        long lost = settle(cause);
        abandonUnfinished();
        if (lost > 0) {
            cause.addSuppressed(new IllegalStateException(lost + " submitted commands were not executed"));
        }
        fatal.complete(cause);
        try {
            onFatal.accept(cause);
        } catch (RuntimeException ignored) {
            // The executor is stopping anyway; the handler's own failure changes nothing.
        }
    }

    /** Executor death: every ticket still in a reply gate or the pending log is abandoned. */
    private void abandonUnfinished() {
        // A pending write is both in a gate and in the pending log: each ticket is abandoned once.
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Waiting w : waiting) {
            if (seen.add(w.session())) {
                for (Session.Slot slot : w.session().gate) {
                    if (seen.add(slot.ticket())) {
                        abandon(slot.ticket());
                    }
                }
            }
        }
        for (Ticket t : pendingTickets) {
            if (seen.add(t)) {
                abandon(t);
            }
        }
    }

    // ---- connection-layer callbacks (Ticket, ReplySink)
    //
    // A callback that throws must not leave the executor half-updated, so its exception is kept
    // and the current step (one command, or one batch of control reports) completes first; then
    // stopIfACallbackFailed() stops the executor as for any bug (Ticket, ADR-002 section 4).

    private Throwable callbackFailure;

    private void callbackFailed(Throwable t) {
        if (callbackFailure == null) {
            callbackFailure = t;
        } else {
            callbackFailure.addSuppressed(t);
        }
    }

    private void stopIfACallbackFailed() {
        if (callbackFailure != null) {
            throw new IllegalStateException("a connection-layer callback failed", callbackFailure);
        }
    }

    private void ticketTaken(Ticket t) {
        try {
            t.taken();
        } catch (Throwable e) {
            callbackFailed(e);
        }
    }

    private void ticketExecuted(Ticket t, Result result, long stagedBytes) {
        try {
            t.executed(result, stagedBytes);
        } catch (Throwable e) {
            callbackFailed(e);
        }
    }

    private void ticketSettled(Ticket t) {
        try {
            t.settled();
        } catch (Throwable e) {
            callbackFailed(e);
        }
    }

    private void ticketReleased(Ticket t) {
        try {
            t.released();
        } catch (Throwable e) {
            callbackFailed(e);
        }
    }

    private void sinkReleased(Session session) {
        try {
            session.sink.released();
        } catch (Throwable e) {
            callbackFailed(e);
        }
    }

    /** During death: the executor is stopping anyway, so a failing callback changes nothing. */
    private static void abandon(Ticket t) {
        try {
            t.abandoned();
        } catch (Throwable ignored) {
            // nothing more can be done for this ticket
        }
    }

    /** Shutdown, after the stage has closed: nothing may be pending or held (ADR-002, section 6). */
    private void checkStoppedCleanly() {
        if (!pendingLog.isEmpty()) {
            throw new ContractViolation("the stage closed with writes " + pendingLog.peekFirst().seq() + " to "
                    + pendingLog.peekLast().seq() + " neither committed nor failed");
        }
        if (heldSlots != 0) {
            throw new IllegalStateException(heldSlots + " replies are still held after the stage closed");
        }
    }

    /** Applies the commit stage's reports, in the order ADR-003, section 6 requires. */
    private void processControl() {
        String violation = reportedViolation.get();
        if (violation != null) {
            throw new ContractViolation(violation);
        }
        FailureReport failure = reportedFailure.get();
        long progress = reportedProgress.get();
        if (failure != null && failurePoint == NONE) {
            long f = failure.seq();
            // The failure is read before the progress value, so every progress report the stage
            // made before the failure is visible here. The contract says F is that progress + 1;
            // anything else would acknowledge writes no stage reported committed, or none at all.
            if (progress != f - 1) {
                throw new ContractViolation("failed from " + f + ", but the last reported progress is " + progress
                        + " (it must be " + (f - 1) + ")");
            }
            if (f > lastAssigned + 1) {
                throw new ContractViolation("failed from " + f + ", but the last assigned seq is " + lastAssigned);
            }
            if (progress > commitPoint) {
                advanceTo(progress);
            }
            fail(f);
        } else if (failurePoint != NONE) {
            if (progress > commitPoint) {
                throw new ContractViolation("committed through " + progress + " reported after the failure from " + failurePoint);
            }
        } else if (progress > commitPoint) {
            if (progress > lastAssigned) {
                throw new ContractViolation("committed through " + progress + " reported, but the last seq submitted is " + lastAssigned);
            }
            advanceTo(progress);
        }
    }

    private void execute(Session session, Command command, Ticket ticket) {
        Session.Slot slot = switch (command) {
            case Command.Ping p -> other(p.message() == null ? Result.PONG : new Result.Bulk(p.message()), false);
            case Command.Echo e -> other(new Result.Bulk(e.message()), false);
            case Command.Quit q -> other(Result.OK, true);
            case Command.Reject r -> other(new Result.Err(r.error()), r.closeConnection());
            case Command.Get g -> {
                Lookup l = lookup(g.key());
                if (l.otherThanString()) {
                    yield wrongType(l);
                }
                yield read(l.value() == null ? Result.NIL : new Result.Bulk(l.value()), l.dependency());
            }
            case Command.ListRange r -> listRange(r);
            case Command.ListLength n -> {
                Lookup l = lookup(n.key());
                if (l.otherThanList()) {
                    yield wrongType(l);
                }
                yield read(new Result.Int(l.list() == null ? 0 : l.list().length()), l.dependency());
            }
            case Command.HashGet g -> {
                Lookup l = lookup(g.key());
                if (l.otherThanHash()) {
                    yield wrongType(l);
                }
                byte[] value = l.hash() == null ? null : field(g.key(), l.hash(), g.field());
                yield read(value == null ? Result.NIL : new Result.Bulk(value), l.dependency());
            }
            case Command.HashGetAll g -> {
                Lookup l = lookup(g.key());
                if (l.otherThanHash()) {
                    yield wrongType(l);
                }
                yield read(new Result.Array(l.hash() == null ? new byte[0][] : fields(g.key(), l.hash())), l.dependency());
            }
            case Command.HashLength n -> {
                Lookup l = lookup(n.key());
                if (l.otherThanHash()) {
                    yield wrongType(l);
                }
                yield read(new Result.Int(l.hash() == null ? 0 : l.hash().count()), l.dependency());
            }
            case Command.Ttl t -> ttl(t);
            case Command.Mget m -> mget(m.keys());
            case Command.Exists x -> {
                long count = 0;
                long dependency = NONE;
                for (Key key : x.keys()) {
                    Lookup l = lookup(key);
                    count += l.present() ? 1 : 0;
                    dependency = Math.max(dependency, l.dependency());
                }
                yield read(new Result.Int(count), dependency);
            }
            // Every key counts, so every pending write is a dependency; none is pending after a failure.
            case Command.DbSize d -> read(new Result.Int(keys), pendingLog.isEmpty() ? NONE : lastAssigned);
            case Command.Info i -> other(new Result.Bulk(settings.info().of(i, engineInfo())), false);
            case Command.Set s -> failurePoint != NONE ? rejected() : set(s);
            case Command.Del d -> failurePoint != NONE ? rejected() : delete(d.keys());
            case Command.Expire x -> failurePoint != NONE ? rejected() : expire(x);
            case Command.Persist p -> failurePoint != NONE ? rejected() : persist(p);
            case Command.Incr c -> failurePoint != NONE ? rejected() : incr(c);
            case Command.Mset m -> failurePoint != NONE ? rejected() : mset(m);
            case Command.Push p -> failurePoint != NONE ? rejected() : push(p);
            case Command.Pop p -> failurePoint != NONE ? rejected() : pop(p);
            case Command.HashSet s -> failurePoint != NONE ? rejected() : hashSet(s);
            case Command.HashDelete d -> failurePoint != NONE ? rejected() : hashDelete(d);
        };
        if (!(command instanceof Command.Reject) && (failurePoint == NONE || !command.writeClass())) {
            commandsProcessed++;
        }
        if (slot.seq() != NONE) {
            pendingTickets.addLast(ticket); // write() added the record; the two deques stay in step
        }
        ticketExecuted(ticket, slot.result(), slot.seq() != NONE ? pendingLog.peekLast().bytes() : 0);
        session.gate.addLast(slot.with(ticket));
        heldSlots++;
        releaseHead(session);
    }

    /** ADR-010, section 7: what {@code INFO} may show of the engine; keys in committed state only. */
    private EngineInfo engineInfo() {
        return new EngineInfo(lastAssigned, commitPoint, pendingLog.size(), failurePoint, committed.size(),
                committed.volatileCount(), lazilyRemoved + removedBySlices, commandsProcessed,
                memtables == null ? 0 : memtables.charge());
    }

    /** ADR-009, section 5: the expiry is checked before the condition, as in Redis. */
    private Session.Slot set(Command.Set s) {
        long at = Expiry.NONE;
        if (s.ttl() != 0) {
            if (!expiryInRange(s.ttl(), s.unit())) {
                return other(new Result.Err(String.format(INVALID_EXPIRE, "set")), false);
            }
            at = expiryAt(s.ttl(), s.unit());
        }
        if (s.condition() != Command.Condition.ALWAYS) {
            Lookup l = lookup(s.key());
            if (l.present() == (s.condition() == Command.Condition.NX)) {
                return read(Result.NIL, l.dependency()); // changes nothing: a read of what it consulted
            }
        }
        return write(List.of(new Effect.Put(s.key(), s.value(), at)), Result.OK);
    }

    /** ADR-009, section 5: range errors first (they do not depend on the key), then the key. */
    private Session.Slot expire(Command.Expire x) {
        if (!expiryInRange(x.amount(), x.unit())) {
            return other(new Result.Err(String.format(INVALID_EXPIRE,
                    x.unit() == Command.TimeUnit.SECONDS ? "expire" : "pexpire")), false);
        }
        long at = expiryAt(x.amount(), x.unit());
        Lookup l = lookup(x.key());
        if (!l.present()) {
            return read(new Result.Int(0), l.dependency());
        }
        Effect effect = at <= now ? new Effect.Delete(x.key()) : withExpiry(x.key(), l, at);
        return write(List.of(effect), new Result.Int(1));
    }

    private Session.Slot persist(Command.Persist p) {
        Lookup l = lookup(p.key());
        if (!l.present() || l.at() == Expiry.NONE) {
            return read(new Result.Int(0), l.dependency());
        }
        return write(List.of(withExpiry(p.key(), l, Expiry.NONE)), new Result.Int(1));
    }

    /** A new expiry for a live entry: a string's {@code Expire}, or the header of a list or a hash (ADR-010, section 4). */
    private static Effect withExpiry(Key key, Lookup l, long at) {
        if (l.hash() != null) {
            return new Effect.HashWrite(key, new HashHeader(l.hash().generation(), l.hash().count(), at));
        }
        ListHeader h = l.list();
        return h == null ? new Effect.Expire(key, at)
                : new Effect.ListWrite(key, new ListHeader(h.generation(), h.head(), h.tail(), at));
    }

    /**
     * The error for a value of another type: a fact about the value found, so it waits for that value
     * if it is pending (ADR-010, G-2). It changes nothing and gets no seq.
     */
    private Session.Slot wrongType(Lookup l) {
        return read(new Result.Err(WRONG_TYPE), l.dependency());
    }

    /**
     * ADR-010, sections 1 and 5: one write that stages the new header and the pushed elements only,
     * whatever the list's length. An existing list keeps its generation and expiry; a new one starts
     * at index 0 with this write's seq as its generation.
     */
    private Session.Slot push(Command.Push p) {
        Lookup l = lookup(p.key());
        if (l.otherThanList()) {
            return wrongType(l);
        }
        ListHeader old = l.list();
        long generation = old == null ? lastAssigned + 1 : old.generation();
        long head = old == null ? 0 : old.head();
        long tail = old == null ? 0 : old.tail();
        long at = old == null ? Expiry.NONE : old.at();
        byte[][] elements = p.elements();
        long first = tail;
        if (p.left()) {
            elements = reversed(elements); // in index order: the last one sent becomes the head
            head -= elements.length;
            first = head;
        } else {
            tail += elements.length;
        }
        ListHeader header = new ListHeader(generation, head, tail, at);
        return write(List.of(new Effect.ListWrite(p.key(), header, first, elements)), new Result.Int(header.length()));
    }

    private static byte[][] reversed(byte[][] elements) {
        if (elements.length == 1) {
            return elements;
        }
        byte[][] out = new byte[elements.length][];
        for (int i = 0; i < out.length; i++) {
            out[i] = elements[out.length - 1 - i];
        }
        return out;
    }

    /**
     * ADR-010, sections 3 and 5: a gated write whose reply carries what it removed, in pop order. The
     * pop that empties the list deletes the key (L-4). A pop that removes nothing is a read.
     */
    private Session.Slot pop(Command.Pop p) {
        Lookup l = lookup(p.key());
        if (l.otherThanList()) {
            return wrongType(l);
        }
        boolean counted = p.count() != Command.Pop.NO_COUNT;
        ListHeader old = l.list();
        if (old == null) {
            return read(counted ? Result.NIL_ARRAY : Result.NIL, l.dependency());
        }
        if (p.count() == 0) {
            return read(new Result.Array(new byte[0][]), l.dependency());
        }
        long n = counted ? Math.min(p.count(), old.length()) : 1;
        long head = p.left() ? old.head() + n : old.head();
        long tail = p.left() ? old.tail() : old.tail() - n;
        byte[][] popped = p.left() ? elements(p.key(), old, old.head(), head) : reversed(elements(p.key(), old, tail, old.tail()));
        Effect effect = head == tail ? new Effect.Delete(p.key())
                : new Effect.ListWrite(p.key(), new ListHeader(old.generation(), head, tail, old.at()));
        return write(List.of(effect), counted ? new Result.Array(popped) : new Result.Bulk(popped[0]));
    }

    /** {@code LRANGE}, with Redis's index rules: negative from the end, then cut to the list; both ends included. */
    private Session.Slot listRange(Command.ListRange r) {
        Lookup l = lookup(r.key());
        if (l.otherThanList()) {
            return wrongType(l);
        }
        ListHeader h = l.list();
        long length = h == null ? 0 : h.length();
        long start = Math.max(0, r.start() < 0 ? r.start() + length : r.start());
        long stop = Math.min(length - 1, r.stop() < 0 ? r.stop() + length : r.stop());
        byte[][] elements = start > stop ? new byte[0][] : elements(r.key(), h, h.head() + start, h.head() + stop + 1);
        return read(new Result.Array(elements), l.dependency());
    }

    /** The elements of a list a command just looked up, at indexes [from, to): references, no copy of a value. */
    private byte[][] elements(Key key, ListHeader list, long from, long to) {
        PendingValue pending = overlay.get(key);
        if (pending != null) {
            return pending.list().copy(key, from, to, committed);
        }
        byte[][] out = new byte[Math.toIntExact(to - from)][];
        committed.range(key, list.generation(), from, to, out, 0);
        return out;
    }

    /**
     * ADR-010, sections 1 and 5: one write that stages the new header and each distinct field once, with
     * its last value, whatever the hash's size. It always changes data, so it always gets a seq (G-4).
     * The reply counts the fields the hash did not have.
     */
    private Session.Slot hashSet(Command.HashSet s) {
        Lookup l = lookup(s.key());
        if (l.otherThanHash()) {
            return wrongType(l);
        }
        HashHeader old = l.hash();
        Key[] fields = s.fields();
        byte[][] values = s.values();
        if (fields.length > 1) {
            LinkedHashMap<Key, byte[]> last = LinkedHashMap.newLinkedHashMap(fields.length);
            for (int i = 0; i < fields.length; i++) {
                last.put(fields[i], values[i]);
            }
            if (last.size() < fields.length) {
                fields = last.keySet().toArray(Key[]::new);
                values = last.values().toArray(byte[][]::new);
            }
        }
        long added = 0;
        for (Key field : fields) {
            added += old == null || field(s.key(), old, field) == null ? 1 : 0;
        }
        HashHeader header = old == null ? new HashHeader(lastAssigned + 1, added, Expiry.NONE)
                : new HashHeader(old.generation(), old.count() + added, old.at());
        return write(List.of(new Effect.HashWrite(s.key(), header, fields, values, Effect.HashWrite.NO_FIELDS)), new Result.Int(added));
    }

    /**
     * ADR-010, sections 3 and 5: removes the fields the hash has, each counted once. Removing the last one
     * deletes the key (L-4); removing none is a read of what it consulted (G-4).
     */
    private Session.Slot hashDelete(Command.HashDelete d) {
        Lookup l = lookup(d.key());
        if (l.otherThanHash()) {
            return wrongType(l);
        }
        HashHeader old = l.hash();
        HashSet<Key> removed = new HashSet<>();
        if (old != null) {
            for (Key field : d.fields()) {
                if (field(d.key(), old, field) != null) {
                    removed.add(field);
                }
            }
        }
        if (removed.isEmpty()) {
            return read(new Result.Int(0), l.dependency());
        }
        Effect effect = removed.size() == old.count() ? new Effect.Delete(d.key())
                : new Effect.HashWrite(d.key(), new HashHeader(old.generation(), old.count() - removed.size(), old.at()),
                        Effect.HashWrite.NO_FIELDS, Effect.HashWrite.NO_VALUES, removed.toArray(Key[]::new));
        return write(List.of(effect), new Result.Int(removed.size()));
    }

    /** One field of a hash a command just looked up, or null if it does not have it. */
    private byte[] field(Key key, HashHeader hash, Key field) {
        PendingValue pending = overlay.get(key);
        return pending != null ? pending.hash().field(key, field, committed) : committed.field(key, hash.generation(), field);
    }

    /** Every field of a hash a command just looked up, each name then its value: references, no copies. */
    private byte[][] fields(Key key, HashHeader hash) {
        PendingValue pending = overlay.get(key);
        if (pending != null) {
            return pending.hash().all(key, committed);
        }
        FieldArray out = new FieldArray(hash.count());
        committed.fields(key, hash.generation(), out::add);
        return out.full();
    }

    /**
     * ADR-009, section 6. A value that is not a strict integer, or a result that overflows, is an
     * error that changes nothing: no seq, and a read of the entry it consulted (section 2c), because
     * the error is a fact about that value. The new value keeps the old one's expiry.
     */
    private Session.Slot incr(Command.Incr c) {
        Lookup l = lookup(c.key());
        if (l.otherThanString()) {
            return wrongType(l);
        }
        long current = 0;
        if (l.value() != null) {
            if (!StrictInteger.isValid(l.value())) {
                return read(new Result.Err(NOT_AN_INTEGER), l.dependency());
            }
            current = StrictInteger.parse(l.value());
        }
        long result;
        try {
            result = Math.addExact(current, c.by());
        } catch (ArithmeticException overflow) {
            return read(new Result.Err(OVERFLOW), l.dependency());
        }
        byte[] digits = Long.toString(result).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        long at = l.value() == null ? Expiry.NONE : l.at();
        return write(List.of(new Effect.Put(c.key(), digits, at)), new Result.Int(result));
    }

    /**
     * ADR-009, section 7: every key at the same time; the elements are the stored arrays (no copy);
     * the dependency is the highest seq among the overlay entries consulted. A key of another type is
     * nil, as in Redis (ADR-010, section 5).
     */
    private Session.Slot mget(List<Key> keys) {
        byte[][] values = new byte[keys.size()][];
        long dependency = NONE;
        for (int i = 0; i < values.length; i++) {
            Lookup l = lookup(keys.get(i));
            values[i] = l.value();
            dependency = Math.max(dependency, l.dependency());
        }
        return read(new Result.Array(values), dependency);
    }

    /**
     * ADR-009, section 7: one write for every pair, so one seq, one record and one reply; one
     * {@code Put} per distinct key with its last value, in the order of last occurrence, with no
     * expiry (an existing TTL is cleared, as by {@code SET}). It always gets a seq, like {@code SET}.
     */
    private Session.Slot mset(Command.Mset m) {
        LinkedHashMap<Key, byte[]> last = new LinkedHashMap<>();
        for (Command.Mset.Pair p : m.pairs()) {
            last.remove(p.key()); // a later occurrence moves the key to its place
            last.put(p.key(), p.value());
        }
        List<Effect> effects = new ArrayList<>(last.size());
        for (Map.Entry<Key, byte[]> e : last.entrySet()) {
            effects.add(new Effect.Put(e.getKey(), e.getValue(), Expiry.NONE));
        }
        return write(effects, Result.OK);
    }

    /** ADR-009, section 5: PTTL is at - now; TTL rounds half up to seconds. */
    private Session.Slot ttl(Command.Ttl t) {
        Lookup l = lookup(t.key());
        long reply;
        if (!l.present()) {
            reply = -2;
        } else if (l.at() == Expiry.NONE) {
            reply = -1;
        } else {
            long ms = l.at() - now;
            reply = t.unit() == Command.TimeUnit.MILLISECONDS ? ms : (ms + 500) / 1000;
        }
        return read(new Result.Int(reply), l.dependency());
    }

    /**
     * Whether a relative time sent with a command is in range at the executor's time (Redis: seconds
     * beyond ±2^63 / 1000 do not convert to milliseconds, and the sum with now may not pass 2^63 - 1).
     * The executor's time is never negative, so the sum cannot pass -2^63.
     */
    private boolean expiryInRange(long amount, Command.TimeUnit unit) {
        long ms = amount;
        if (unit == Command.TimeUnit.SECONDS) {
            if (amount > Long.MAX_VALUE / 1000 || amount < Long.MIN_VALUE / 1000) {
                return false;
            }
            ms = amount * 1000;
        }
        return ms <= Long.MAX_VALUE - now;
    }

    /**
     * The absolute expiry of a relative time that {@link #expiryInRange} accepted. It may be at or
     * before now (then {@code EXPIRE} deletes the key); it is never {@link Expiry#NONE}, because the
     * executor's time is never negative and a sum equal to -2^63 would need now = 0 and the most
     * negative amount, which is at or before now and so deletes.
     */
    private long expiryAt(long amount, Command.TimeUnit unit) {
        return now + (unit == Command.TimeUnit.SECONDS ? amount * 1000 : amount);
    }

    private Session.Slot delete(List<Key> keys) {
        List<Effect> effects = new ArrayList<>();
        HashSet<Key> seen = new HashSet<>();
        long dependency = NONE;
        for (Key key : keys) {
            if (!seen.add(key)) {
                continue; // a key named twice is deleted once, as in Redis (compat.sh: del-repeated-key)
            }
            Lookup l = lookup(key);
            dependency = Math.max(dependency, l.dependency());
            if (l.present()) {
                effects.add(new Effect.Delete(key));
            }
        }
        if (effects.isEmpty()) {
            // Changes nothing: no seq; a read of what it observed (ADR-003, section 2).
            return read(new Result.Int(0), dependency);
        }
        return write(effects, new Result.Int(effects.size()));
    }

    private Session.Slot write(List<Effect> effects, Result result) {
        long bytes = WriteCharge.PER_WRITE;
        List<PendingValue> entries = new ArrayList<>(effects.size());
        long seq = lastAssigned + 1;
        for (Effect e : effects) {
            bytes += e.stagedBytes();
            entries.add(resulting(seq, e)); // from the state before this write
        }
        lastAssigned = seq;
        CommitRecord record = new CommitRecord(seq, now, effects, bytes);
        pendingLog.addLast(record);
        for (int i = 0; i < effects.size(); i++) {
            Key key = effects.get(i).key();
            PendingValue before = overlay.put(key, entries.get(i));
            boolean counted = before != null ? !before.deleted() : committed.find(key) != null;
            keys += (entries.get(i).deleted() ? 0 : 1) - (counted ? 1 : 0);
        }
        stage.submit(record);
        return new Session.Slot(result, seq, seq, seq, now, false);
    }

    /**
     * The overlay entry an effect leaves: an Expire keeps the value the key has before it. A list
     * or hash write changes the key's pending list or hash in place; it is the only effect of its write.
     */
    private PendingValue resulting(long seq, Effect e) {
        return switch (e) {
            case Effect.Put p -> new PendingValue(seq, p.value(), null, null, p.at());
            case Effect.Delete d -> new PendingValue(seq, null, null, null, Expiry.NONE);
            case Effect.Expire x -> new PendingValue(seq, lookup(x.key()).value(), null, null, x.at());
            case Effect.ListWrite w -> {
                PendingList list = pendingList(seq, w);
                list.apply(seq, w);
                yield new PendingValue(seq, null, list, null, w.header().at());
            }
            case Effect.HashWrite w -> {
                PendingHash hash = pendingHash(seq, w);
                hash.apply(seq, w);
                yield new PendingValue(seq, null, null, hash, w.header().at());
            }
        };
    }

    /** The pending list a write changes: a new one, the one in the overlay, or a window over the committed list. */
    private PendingList pendingList(long seq, Effect.ListWrite w) {
        long generation = w.header().generation();
        if (generation == seq) {
            return new PendingList(generation);
        }
        PendingValue pending = overlay.get(w.key());
        if (pending != null) {
            return pending.list();
        }
        return new PendingList(committed.find(w.key()).list());
    }

    /** The pending hash a write changes: a new one, the one in the overlay, or one over the committed hash. */
    private PendingHash pendingHash(long seq, Effect.HashWrite w) {
        if (w.header().generation() == seq) {
            return new PendingHash(seq);
        }
        PendingValue pending = overlay.get(w.key());
        return pending != null ? pending.hash() : new PendingHash(committed.find(w.key()).hash());
    }

    private Session.Slot read(Result result, long dependency) {
        return new Session.Slot(result, dependency, NONE, lastAssigned, now, false);
    }

    private Session.Slot other(Result result, boolean closeConnection) {
        return new Session.Slot(result, NONE, NONE, lastAssigned, now, closeConnection);
    }

    private Session.Slot rejected() {
        return other(new Result.Err(String.format(READ_ONLY, failurePoint)), false);
    }

    private static final Lookup ABSENT = new Lookup(null, null, null, Expiry.NONE, NONE);

    /**
     * What a command sees for a key at the executor's time: the overlay's latest pending entry, else
     * committed state; an expired entry is absent. A pending entry is a dependency whether it is live
     * or expired (ADR-009, section 2). An expired committed entry is removed here if the removal rule
     * allows it (lazy expiry).
     */
    private Lookup lookup(Key key) {
        PendingValue pending = overlay.get(key);
        if (pending != null) {
            if (pending.deleted() || !Expiry.live(pending.at(), now)) {
                return new Lookup(null, null, null, Expiry.NONE, pending.seq());
            }
            return new Lookup(pending.value(), pending.listHeader(), pending.hashHeader(), pending.at(), pending.seq());
        }
        CommittedStore.Found found = committed.find(key);
        if (found == null) {
            return ABSENT;
        }
        if (!Expiry.live(found.at(), now)) {
            if (removable(key, found.at())) {
                removeExpired(key);
                lazilyRemoved++;
            }
            return ABSENT;
        }
        return new Lookup(found.value(), found.list(), found.hash(), found.at(), NONE);
    }

    /** Moves every pending write with seq at most {@code seq} into committed state, in seq order. */
    private void advanceTo(long seq) {
        CommitRecord head;
        while ((head = pendingLog.peekFirst()) != null && head.seq() <= seq) {
            pendingLog.removeFirst();
            ticketSettled(pendingTickets.removeFirst());
            committed.apply(head); // never consults the clock (E-1)
            if (memtables != null) {
                memtables.apply(head); // at the commit, never at the execution: a write that fails is in none (ADR-011, section 2)
                if (memtables.mustFreeze()) {
                    // The next record to be applied, if there is one, has the lowest time of all that follow (ADR-009, E-5).
                    CommitRecord next = pendingLog.peekFirst();
                    memtables.freeze(next == null ? now : next.time());
                }
            }
            for (Effect e : head.effects()) {
                PendingValue latest = overlay.get(e.key());
                if (latest != null && latest.seq() == head.seq()) {
                    overlay.remove(e.key()); // a later pending write to the key keeps it in the overlay
                } else if (latest != null && latest.list() != null) {
                    latest.list().committed(head.seq()); // only this write's own run leaves (ADR-010, section 2)
                } else if (latest != null && latest.hash() != null && e instanceof Effect.HashWrite w
                        && w.header().generation() == latest.hashHeader().generation()) {
                    latest.hash().committed(head.seq(), w); // only this write's own changes leave
                }
            }
        }
        commitPoint = seq;
        slicesBlocked = false; // what blocked removal may have committed
        releaseWaiting();
    }

    /** Failure from seq {@code f}: everything pending is discarded and the engine is read-only. */
    private void fail(long f) {
        failurePoint = f;
        pendingLog.clear();
        Ticket t;
        while ((t = pendingTickets.pollFirst()) != null) {
            ticketSettled(t); // discarded: its pending-write credit returns at once (ADR-003, section 6)
        }
        overlay.clear();
        keys = committed.size();
        slicesBlocked = false;
        releaseWaiting();
    }

    /** The result a slot leaves with now, or null if it must keep waiting. */
    private Result releasable(Session.Slot slot) {
        if (slot.dependency() <= commitPoint) {
            return slot.result();
        }
        if (failurePoint != NONE && slot.dependency() >= failurePoint) {
            String text = slot.seq() != NONE ? UNCERTAIN_WRITE : UNCERTAIN_DEPENDENT;
            return new Result.Err(String.format(text, failurePoint));
        }
        return null;
    }

    /** Releases the session's gate from the head, in order, up to the first slot that must wait. */
    private void releaseHead(Session session) {
        boolean released = false;
        Session.Slot head;
        while ((head = session.gate.peekFirst()) != null) {
            Result result = releasable(head);
            if (result == null) {
                break;
            }
            session.gate.removeFirst();
            heldSlots--;
            session.deliver(new Reply(result, head.seq(), head.position(), head.time(), head.closeConnection(), head.ticket()));
            ticketReleased(head.ticket());
            released = true;
        }
        if (head == null) {
            session.queuedDependency = Session.NOT_QUEUED;
        } else if (session.queuedDependency != head.dependency()) {
            session.queuedDependency = head.dependency();
            waiting.add(new Waiting(head.dependency(), session));
        }
        if (released) {
            sinkReleased(session);
        }
    }

    /** Releases every session whose head slot can now leave. */
    private void releaseWaiting() {
        if (failurePoint != NONE) {
            // Every slot can leave now; take the whole queue at once so nothing is visited twice.
            List<Waiting> all = new ArrayList<>(waiting);
            waiting.clear();
            for (Waiting w : all) {
                if (w.session().queuedDependency == w.dependency()) {
                    w.session().queuedDependency = Session.NOT_QUEUED;
                    releaseHead(w.session());
                }
            }
            return;
        }
        Waiting w;
        while ((w = waiting.peek()) != null && w.dependency() <= commitPoint) {
            waiting.poll();
            if (w.session().queuedDependency != w.dependency()) {
                continue; // stale: the session's head changed since this entry was added
            }
            w.session().queuedDependency = Session.NOT_QUEUED;
            releaseHead(w.session());
        }
    }

    private List<String> invariantViolations() {
        List<String> problems = new ArrayList<>();
        if (commitPoint > lastAssigned) {
            problems.add("commit point " + commitPoint + " is past the last assigned seq " + lastAssigned);
        }
        if (pendingTickets.size() != pendingLog.size()) {
            problems.add(pendingTickets.size() + " pending tickets for " + pendingLog.size() + " pending writes");
        }
        if (failurePoint != NONE) {
            if (commitPoint != failurePoint - 1) {
                problems.add("after the failure from " + failurePoint + " the commit point is " + commitPoint);
            }
            if (!pendingLog.isEmpty() || !overlay.isEmpty()) {
                problems.add("the pending log or overlay is not empty after the failure");
            }
            if (keys != committed.size()) {
                problems.add("after the failure " + keys + " keys are counted, but " + committed.size() + " are committed");
            }
            return problems;
        }
        String storeProblem = committed.check();
        if (!storeProblem.isEmpty()) {
            problems.add(storeProblem);
        }
        long expected = commitPoint + 1;
        long previousTime = Long.MIN_VALUE;
        Map<Key, StoreView.PendingEntry> latest = new HashMap<>(); // recomputed from the log, a whole value per key
        for (CommitRecord r : pendingLog) {
            if (r.seq() != expected) {
                problems.add("pending log has seq " + r.seq() + " where " + expected + " was expected");
            }
            if (r.time() < previousTime) {
                problems.add("pending record " + r.seq() + " has time " + r.time() + ", before the previous record's " + previousTime);
            }
            previousTime = r.time();
            expected = r.seq() + 1;
            for (Effect e : r.effects()) {
                StoreView.PendingEntry before = latest.get(e.key());
                latest.put(e.key(), switch (e) {
                    case Effect.Put p -> new StoreView.PendingEntry(r.seq(), p.value(), null, null, p.at());
                    case Effect.Delete d -> new StoreView.PendingEntry(r.seq(), null, null, null, Expiry.NONE);
                    // An Expire keeps the value before it; that may come from committed state.
                    case Effect.Expire x -> new StoreView.PendingEntry(r.seq(),
                            before != null ? before.value() : committed.find(x.key()).value(), null, null, x.at());
                    case Effect.ListWrite w -> new StoreView.PendingEntry(r.seq(), null,
                            recomputed(r.seq(), w, before != null ? before.list() : listEntry(w.key(), committed.find(w.key()))),
                            null, w.header().at());
                    case Effect.HashWrite w -> new StoreView.PendingEntry(r.seq(), null, null,
                            recomputed(r.seq(), w, before != null ? before.hash() : hashEntry(w.key(), committed.find(w.key()))),
                            w.header().at());
                });
            }
        }
        if (expected != lastAssigned + 1) {
            problems.add("pending log ends at " + (expected - 1) + " but the last assigned seq is " + lastAssigned);
        }
        long counted = committed.size();
        for (Map.Entry<Key, StoreView.PendingEntry> e : latest.entrySet()) {
            counted += (e.getValue().deleted() ? 0 : 1) - (committed.find(e.getKey()) == null ? 0 : 1);
        }
        if (keys != counted) {
            problems.add(keys + " keys are counted, but the committed entries and the pending log give " + counted);
        }
        if (!latest.keySet().equals(overlay.keySet())) {
            problems.add("overlay keys " + overlay.keySet() + " differ from the pending log's " + latest.keySet());
        } else {
            for (Map.Entry<Key, StoreView.PendingEntry> e : latest.entrySet()) {
                PendingValue o = overlay.get(e.getKey());
                if (o.seq() != e.getValue().seq() || !Arrays.equals(o.value(), e.getValue().value())
                        || o.at() != e.getValue().at() || !sameList(listEntry(e.getKey(), o), e.getValue().list())
                        || !sameHash(hashEntry(e.getKey(), o), e.getValue().hash())
                        || (o.hash() != null && o.hashHeader().count() != e.getValue().hash().fields().size())) {
                    problems.add("overlay entry for " + e.getKey() + " is not the latest pending write");
                }
            }
        }
        return problems;
    }

    /** A list write applied to a whole list, element by element: the plain way, to compare the overlay with. */
    private static StoreView.ListEntry recomputed(long seq, Effect.ListWrite w, StoreView.ListEntry before) {
        ListHeader h = w.header();
        byte[][] all = new byte[Math.toIntExact(h.length())][];
        if (h.generation() != seq) {
            for (int i = 0; i < before.elements().size(); i++) {
                long index = before.head() + i;
                if (index >= h.head() && index < h.tail()) {
                    all[(int) (index - h.head())] = before.elements().get(i);
                }
            }
        }
        for (int i = 0; i < w.elements().length; i++) {
            all[(int) (w.first() + i - h.head())] = w.elements()[i]; // a reused index: the newer element (L-6)
        }
        return new StoreView.ListEntry(h.generation(), h.head(), Arrays.asList(all));
    }

    private static boolean sameList(StoreView.ListEntry a, StoreView.ListEntry b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.generation() == b.generation() && a.head() == b.head()
                && Arrays.deepEquals(a.elements().toArray(), b.elements().toArray());
    }

    /** A hash write applied to a whole hash, copied: the plain way, to compare the overlay with. */
    private static StoreView.HashEntry recomputed(long seq, Effect.HashWrite w, StoreView.HashEntry before) {
        Map<Key, byte[]> all = w.header().generation() == seq ? new HashMap<>() : new HashMap<>(before.fields());
        for (int i = 0; i < w.fields().length; i++) {
            all.put(w.fields()[i], w.values()[i]);
        }
        for (Key field : w.removed()) {
            all.remove(field);
        }
        return new StoreView.HashEntry(w.header().generation(), all);
    }

    private static boolean sameHash(StoreView.HashEntry a, StoreView.HashEntry b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.generation() != b.generation() || !a.fields().keySet().equals(b.fields().keySet())) {
            return false;
        }
        return a.fields().entrySet().stream().allMatch(e -> Arrays.equals(e.getValue(), b.fields().get(e.getKey())));
    }

    /** A copy of a pending hash for {@link StoreView}; null for another type. */
    private StoreView.HashEntry hashEntry(Key key, PendingValue p) {
        return p.hash() == null ? null : hashEntry(p.hashHeader().generation(), p.hash().all(key, committed));
    }

    /** A copy of a committed hash for {@link StoreView}; null for another type or no entry. */
    private StoreView.HashEntry hashEntry(Key key, CommittedStore.Found found) {
        if (found == null || found.hash() == null) {
            return null;
        }
        FieldArray all = new FieldArray(found.hash().count());
        committed.fields(key, found.hash().generation(), all::add);
        return hashEntry(found.hash().generation(), all.full());
    }

    private static StoreView.HashEntry hashEntry(long generation, byte[][] namesAndValues) {
        Map<Key, byte[]> fields = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            fields.put(Key.of(namesAndValues[i]), namesAndValues[i + 1]);
        }
        return new StoreView.HashEntry(generation, fields);
    }

    /** A copy of a pending list for {@link StoreView}; null for another type. */
    private StoreView.ListEntry listEntry(Key key, PendingValue p) {
        ListHeader h = p.listHeader();
        return h == null ? null : new StoreView.ListEntry(h.generation(), h.head(),
                Arrays.asList(p.list().copy(key, h.head(), h.tail(), committed)));
    }

    /** A copy of a committed list for {@link StoreView}; null for another type or no entry. */
    private StoreView.ListEntry listEntry(Key key, CommittedStore.Found found) {
        ListHeader h = found == null ? null : found.list();
        if (h == null) {
            return null;
        }
        byte[][] all = new byte[Math.toIntExact(h.length())][];
        committed.range(key, h.generation(), h.head(), h.tail(), all, 0);
        return new StoreView.ListEntry(h.generation(), h.head(), Arrays.asList(all));
    }

    private final class View implements StoreView {
        @Override
        public long commitPoint() {
            return commitPoint;
        }

        @Override
        public long lastAssigned() {
            return lastAssigned;
        }

        @Override
        public long failurePoint() {
            return failurePoint;
        }

        @Override
        public List<Long> pendingSeqs() {
            return pendingLog.stream().map(CommitRecord::seq).toList();
        }

        @Override
        public Map<Key, PendingEntry> overlay() {
            Map<Key, PendingEntry> copy = new LinkedHashMap<>();
            overlay.forEach((k, p) -> copy.put(k, new PendingEntry(p.seq(), p.value(), listEntry(k, p), hashEntry(k, p), p.at())));
            return copy;
        }

        @Override
        public Map<Key, byte[]> committed() {
            Map<Key, byte[]> copy = new LinkedHashMap<>();
            committed.forEach((k, found) -> copy.put(k, found.value()));
            return copy;
        }

        @Override
        public Map<Key, Entry> committedEntries() {
            Map<Key, Entry> copy = new LinkedHashMap<>();
            committed.forEach((k, found) -> copy.put(k, new Entry(found.value(), listEntry(k, found), hashEntry(k, found), found.at())));
            return copy;
        }

        @Override
        public long now() {
            return now;
        }

        @Override
        public int volatileCount() {
            return committed.volatileCount();
        }

        @Override
        public ExpiryStats expiryStats() {
            return new ExpiryStats(slices, examined, removedBySlices, blockedSamples, lazilyRemoved,
                    mostSlicesBetweenInboxChecks);
        }

        @Override
        public int heldReplies(Session session) {
            return session.gate.size();
        }

        @Override
        public List<String> invariantViolations() {
            return CommandExecutor.this.invariantViolations();
        }
    }

    private record Submission(Session session, Command command, Ticket ticket) {
    }

    private record Call<T>(Function<StoreView, T> task, CompletableFuture<T> result) {
        void runOn(StoreView view) {
            try {
                result.complete(task.apply(view));
            } catch (RuntimeException | AssertionError e) {
                result.completeExceptionally(e);
            }
        }
    }

    /**
     * What a command saw for a key: its string, or the header of its list or hash (all null if
     * absent or expired), expiry, and dependency.
     */
    private record Lookup(byte[] value, ListHeader list, HashHeader hash, long at, long dependency) {
        boolean present() {
            return value != null || list != null || hash != null;
        }

        /** Present, and not a string: {@code WRONGTYPE} for a string command. An absent key is no type's. */
        boolean otherThanString() {
            return list != null || hash != null;
        }

        boolean otherThanList() {
            return value != null || hash != null;
        }

        boolean otherThanHash() {
            return value != null || list != null;
        }
    }

    /** An overlay entry: the latest pending seq, and the resulting string, list or hash (all null for a delete). */
    private record PendingValue(long seq, byte[] value, PendingList list, PendingHash hash, long at) {
        boolean deleted() {
            return value == null && list == null && hash == null;
        }

        ListHeader listHeader() {
            return list == null ? null : list.header();
        }

        HashHeader hashHeader() {
            return hash == null ? null : hash.header();
        }
    }

    private record Waiting(long dependency, Session session) {
    }

    private record FailureReport(long seq, Throwable cause) {
    }

    /** The commit stage broke its contract (ADR-003, section 8). */
    static final class ContractViolation extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        ContractViolation(String message) {
            super("commit stage contract broken: " + message);
        }
    }
}
