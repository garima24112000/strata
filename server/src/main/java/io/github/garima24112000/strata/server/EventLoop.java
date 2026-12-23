package io.github.garima24112000.strata.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The event-loop connection layer (ADR-001): one platform thread with a selector serves every
 * connection. It never blocks except in {@code select}; other threads reach it only through
 * {@link LoopWakeups}.
 *
 * <p>A turn is one select, then each ready connection served at most once: its tasks first, then
 * connections whose key was selected, then connections that were signalled, then those left over
 * from the last turn by the command budget, then those whose stall deadline has passed. Within its
 * service a connection reads at most {@link #READ_BUDGET} bytes, has at most
 * {@link ServerConfig#loopCommandsPerTurn()} commands admitted and writes at most
 * {@link #WRITE_BUDGET} bytes (ADR-001, section 2).
 */
final class EventLoop implements ConnectionLayer {
    /** One read per connection per turn, into the shared input buffer. */
    static final int READ_BUDGET = 16 * 1024;
    /** The most written per connection per turn, from the shared staging buffer. */
    static final int WRITE_BUDGET = 64 * 1024;
    /** A reply longer than this is copied into the staging buffer a slice at a time. */
    static final int LARGE_REPLY = 16 * 1024;

    final StrataServer server;
    final LoopWakeups wakeups;
    /** Shared by every connection; loop thread only. Direct, so the JDK makes no copy of its own. */
    final ByteBuffer input = ByteBuffer.allocateDirect(READ_BUDGET);
    final ByteBuffer staging = ByteBuffer.allocateDirect(WRITE_BUDGET);
    private final Selector selector;
    private final Thread thread;
    private final CompletableFuture<Void> exited = new CompletableFuture<>();
    /** Connections whose stall timer may be running. Loop thread only. */
    private final Set<LoopConnection> stallWatch = new HashSet<>();
    private final Set<LoopConnection> registered = new HashSet<>();
    /** Connections that used up their command budget with input left: served in the next turn. */
    private List<LoopConnection> again = new ArrayList<>();
    private List<LoopConnection> spare = new ArrayList<>();
    private volatile boolean running = true;
    /** The current turn's number; loop thread only. */
    long turn;
    /** Select calls that returned (tests). */
    volatile long selects;

    EventLoop(StrataServer server) throws IOException {
        this.server = server;
        this.selector = Selector.open();
        this.wakeups = new LoopWakeups(LoopWakeups.of(selector));
        this.thread = Thread.ofPlatform().name("strata-loop").unstarted(this::run);
    }

    @Override
    public void start() {
        thread.start();
    }

    @Override
    public Connection open(long id, SocketChannel channel, StrataServer s) throws IOException {
        channel.configureBlocking(false);
        return new LoopConnection(id, channel, s, this);
    }

    /** Whether the loop thread has exited (after {@link #stop} or a bug). */
    boolean exited() {
        return exited.isDone();
    }

    boolean onLoopThread() {
        return Thread.currentThread() == thread;
    }

    /**
     * Waits for {@code done}, at most {@code limit}, but never for a loop that has exited: every
     * wait on a task ends when the loop exits (ADR-001, section 5).
     */
    void await(CompletableFuture<?> done, Duration limit) throws InterruptedException {
        try {
            CompletableFuture.anyOf(done, exited).get(Math.max(0, limit.toNanos()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException | TimeoutException e) {
            // the loop died, or the time is up: stop waiting either way
        }
    }

    @Override
    public void stop(Duration limit) throws InterruptedException {
        wakeups.post(() -> running = false);
        thread.join(Math.max(1, limit.toMillis()));
    }

    // ---- the loop thread

    void register(LoopConnection c) {
        try {
            c.key = c.channel.register(selector, SelectionKey.OP_READ, c);
            registered.add(c);
        } catch (IOException e) {
            // closed before it was registered (ClosedChannelException): serve it so its state is freed
        }
        service(c);
    }

    void forget(LoopConnection c) {
        registered.remove(c);
        stallWatch.remove(c);
    }

    /** The connection's stall deadline changed (System.nanoTime(), or none). */
    void watchStall(LoopConnection c, boolean watching) {
        if (watching) {
            stallWatch.add(c);
        } else {
            stallWatch.remove(c);
        }
    }

    private void run() {
        List<Runnable> tasks = new ArrayList<>();
        List<LoopWakeups.Ready> ready = new ArrayList<>();
        boolean died = false;
        try {
            while (running) {
                // Work left over from the last turn: look for readiness, but do not sleep.
                wakeups.await(again.isEmpty() ? nanosToEarliestDeadline() : 0, tasks, ready);
                selects++;
                turn++;
                // Last turn's leftovers are served after this turn's ready connections; whatever
                // this turn leaves over goes in the other list.
                List<LoopConnection> leftOver = again;
                again = spare;
                spare = leftOver;
                for (Runnable t : tasks) {
                    t.run();
                }
                tasks.clear();
                Set<SelectionKey> keys = selector.selectedKeys();
                List<LoopConnection> selected = new ArrayList<>(keys.size());
                for (SelectionKey k : keys) {
                    LoopConnection c = (LoopConnection) k.attachment();
                    if (k.isValid() && k.isReadable()) {
                        c.readable = true;
                    }
                    selected.add(c);
                }
                keys.clear();
                for (LoopConnection c : selected) {
                    service(c);
                }
                for (LoopWakeups.Ready r : ready) {
                    service((LoopConnection) r);
                }
                ready.clear();
                for (LoopConnection c : leftOver) {
                    service(c);
                }
                leftOver.clear();
                if (!stallWatch.isEmpty()) {
                    long now = System.nanoTime();
                    for (LoopConnection c : List.copyOf(stallWatch)) {
                        if (c.stallDeadline - now <= 0) {
                            service(c);
                        }
                    }
                }
            }
        } catch (Throwable bug) {
            died = true;
            server.fatal(bug);
        } finally {
            running = false;
            for (LoopConnection c : List.copyOf(registered)) {
                c.close("the event loop stopped");
            }
            try {
                selector.close();
            } catch (IOException e) {
                server.log.warn("error while closing the selector: " + e.getMessage());
            }
            if (died) {
                server.credits.connectionsAbandoned();
            }
            exited.complete(null);
        }
    }

    private long nanosToEarliestDeadline() {
        if (stallWatch.isEmpty()) {
            return LoopWakeups.NO_DEADLINE;
        }
        long now = System.nanoTime();
        long min = Long.MAX_VALUE;
        for (LoopConnection c : stallWatch) {
            min = Math.min(min, c.stallDeadline - now);
        }
        return min == LoopWakeups.NO_DEADLINE ? min - 1 : min;
    }

    /**
     * Serves {@code c} in the next turn, after the connections that are ready then (ADR-001,
     * section 2: per-turn budget). Loop thread only; the next select does not sleep.
     */
    void serveNextTurn(LoopConnection c) {
        again.add(c);
    }

    /** Serves one connection, at most once per turn. */
    void service(LoopConnection c) {
        if (c.servedTurn == turn) {
            return;
        }
        c.servedTurn = turn;
        c.serve();
    }
}
