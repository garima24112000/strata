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

    private final CommitStage stage;
    private final Consumer<Throwable> onFatal;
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
    private final Map<Key, byte[]> committed = new HashMap<>();
    private final ArrayDeque<CommitRecord> pendingLog = new ArrayDeque<>();
    /** The ticket of each write in the pending log, in the same order. */
    private final ArrayDeque<Ticket> pendingTickets = new ArrayDeque<>();
    private final Map<Key, StoreView.PendingEntry> overlay = new HashMap<>();
    private final PriorityQueue<Waiting> waiting = new PriorityQueue<>(Comparator.comparingLong(Waiting::dependency));
    private long lastAssigned;
    private long commitPoint;
    private long failurePoint = NONE;
    /** Slots in every session's gate, held or not yet released. */
    private long heldSlots;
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
        this.stage = Objects.requireNonNull(stage, "stage");
        this.onFatal = Objects.requireNonNull(onFatal, "onFatal");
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
                // Read before the control inbox: once the stage is closed, all its reports are there.
                boolean stageDone = stageClosed;
                processControl();
                stopIfACallbackFailed();
                if (item == null) {
                    if (stageDone) {
                        checkStoppedCleanly();
                        return;
                    }
                    while (!wakeRequested.get()) {
                        LockSupport.park(this);
                    }
                } else if (item == DRAIN) {
                    drained.complete(null); // keep running: the stage's last reports are still to come
                } else if (item instanceof Submission s) {
                    ticketTaken(s.ticket());
                    execute(s.session(), s.command(), s.ticket());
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
                yield read(l.value() == null ? Result.NIL : new Result.Bulk(l.value()), l.dependency());
            }
            case Command.Exists x -> {
                long count = 0;
                long dependency = NONE;
                for (Key key : x.keys()) {
                    Lookup l = lookup(key);
                    count += l.value() == null ? 0 : 1;
                    dependency = Math.max(dependency, l.dependency());
                }
                yield read(new Result.Int(count), dependency);
            }
            case Command.Set s -> failurePoint != NONE ? rejected()
                    : write(List.of(new Effect(s.key(), s.value())), Result.OK);
            case Command.Del d -> failurePoint != NONE ? rejected() : delete(d.keys());
        };
        if (slot.seq() != NONE) {
            pendingTickets.addLast(ticket); // write() added the record; the two deques stay in step
        }
        ticketExecuted(ticket, slot.result(), slot.seq() != NONE ? pendingLog.peekLast().bytes() : 0);
        session.gate.addLast(slot.with(ticket));
        heldSlots++;
        releaseHead(session);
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
            if (l.value() != null) {
                effects.add(new Effect(key, null));
            }
        }
        if (effects.isEmpty()) {
            // Changes nothing: no seq; a read of what it observed (ADR-003, section 2).
            return read(new Result.Int(0), dependency);
        }
        return write(effects, new Result.Int(effects.size()));
    }

    private Session.Slot write(List<Effect> effects, Result result) {
        long seq = ++lastAssigned;
        long bytes = 0;
        for (Effect e : effects) {
            bytes += e.key().length() + (e.value() == null ? 0 : e.value().length);
        }
        CommitRecord record = new CommitRecord(seq, effects, bytes);
        pendingLog.addLast(record);
        for (Effect e : effects) {
            overlay.put(e.key(), new StoreView.PendingEntry(seq, e.value()));
        }
        stage.submit(record);
        return new Session.Slot(result, seq, seq, seq, false);
    }

    private Session.Slot read(Result result, long dependency) {
        return new Session.Slot(result, dependency, NONE, lastAssigned, false);
    }

    private Session.Slot other(Result result, boolean closeConnection) {
        return new Session.Slot(result, NONE, NONE, lastAssigned, closeConnection);
    }

    private Session.Slot rejected() {
        return other(new Result.Err(String.format(READ_ONLY, failurePoint)), false);
    }

    /** What a command sees for a key: the overlay's latest pending entry, else committed state. */
    private Lookup lookup(Key key) {
        StoreView.PendingEntry pending = overlay.get(key);
        if (pending != null) {
            return new Lookup(pending.value(), pending.seq());
        }
        return new Lookup(committed.get(key), NONE);
    }

    /** Moves every pending write with seq at most {@code seq} into committed state, in seq order. */
    private void advanceTo(long seq) {
        CommitRecord head;
        while ((head = pendingLog.peekFirst()) != null && head.seq() <= seq) {
            pendingLog.removeFirst();
            ticketSettled(pendingTickets.removeFirst());
            for (Effect e : head.effects()) {
                if (e.isDelete()) {
                    committed.remove(e.key());
                } else {
                    committed.put(e.key(), e.value());
                }
                StoreView.PendingEntry latest = overlay.get(e.key());
                if (latest != null && latest.seq() == head.seq()) {
                    overlay.remove(e.key()); // a later pending write to the key keeps it in the overlay
                }
            }
        }
        commitPoint = seq;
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
            session.deliver(new Reply(result, head.seq(), head.position(), head.closeConnection(), head.ticket()));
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
            return problems;
        }
        long expected = commitPoint + 1;
        Map<Key, StoreView.PendingEntry> latest = new HashMap<>();
        for (CommitRecord r : pendingLog) {
            if (r.seq() != expected) {
                problems.add("pending log has seq " + r.seq() + " where " + expected + " was expected");
            }
            expected = r.seq() + 1;
            for (Effect e : r.effects()) {
                latest.put(e.key(), new StoreView.PendingEntry(r.seq(), e.value()));
            }
        }
        if (expected != lastAssigned + 1) {
            problems.add("pending log ends at " + (expected - 1) + " but the last assigned seq is " + lastAssigned);
        }
        if (!latest.keySet().equals(overlay.keySet())) {
            problems.add("overlay keys " + overlay.keySet() + " differ from the pending log's " + latest.keySet());
        } else {
            for (Map.Entry<Key, StoreView.PendingEntry> e : latest.entrySet()) {
                StoreView.PendingEntry o = overlay.get(e.getKey());
                if (o.seq() != e.getValue().seq() || !Arrays.equals(o.value(), e.getValue().value())) {
                    problems.add("overlay entry for " + e.getKey() + " is not the latest pending write");
                }
            }
        }
        return problems;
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
            return new LinkedHashMap<>(overlay);
        }

        @Override
        public Map<Key, byte[]> committed() {
            return new LinkedHashMap<>(committed);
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

    private record Lookup(byte[] value, long dependency) {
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
