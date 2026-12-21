package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.RespLimits;
import io.github.garima24112000.strata.protocol.RespParser;
import io.github.garima24112000.strata.protocol.RespProtocolException;
import io.github.garima24112000.strata.protocol.RespValue;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One connection of the event loop (ADR-001, section 2). Everything here except {@link #wake},
 * {@link #stopAdmitting}, {@link #awaitAdmissionStopped}, the probes and {@link Connection#close}
 * runs on the loop thread.
 *
 * <p>States: READING (OP_READ on), a parked command (OP_READ off until it is admitted and the kept
 * input is parsed), input kept because the turn's command budget was used up (OP_READ off; served
 * again next turn), LAST_COMMAND (QUIT or a protocol error decoded: nothing more is read),
 * INPUT_ENDED, ADMISSION_STOPPED, and closed. OP_WRITE is on only while there is work to write that
 * the last turn did not finish.
 */
final class LoopConnection extends Connection implements LoopWakeups.Ready {
    enum State { READING, LAST_COMMAND, INPUT_ENDED, ADMISSION_STOPPED }

    /** Where a parked command waits (ADR-002, section 2: the order credits are taken in). */
    enum Stage { CONNECTION, PENDING_WRITE, INBOX }

    private static final long NO_DEADLINE = Long.MAX_VALUE;

    private final EventLoop loop;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final CompletableFuture<Void> admissionStopped = new CompletableFuture<>();
    private final RespParser parser = RespParser.forRequests(RespLimits.defaults());
    private volatile boolean parkedForConnectionCredit;
    /** The most commands admitted in one turn so far (tests). */
    volatile int mostAdmittedInOneTurn;
    /** The most bytes read from the socket in one turn so far (tests). */
    volatile int mostReadInOneTurn;
    /** The most replies taken from the outbound queue in one turn so far (tests). */
    volatile int mostRepliesInOneTurn;
    /** Input bytes copied into kept input so far (tests): each byte at most once. */
    volatile long keptBytesCopied;

    // Loop thread only.
    SelectionKey key;
    long servedTurn = -1;
    boolean readable;
    long stallDeadline = NO_DEADLINE;
    private State state = State.READING;
    private long consumed;
    private Parked parked;
    /**
     * Unparsed input kept while a command is parked or the turn's command budget is used up;
     * otherwise null. Copied once from the shared input buffer, then consumed in place.
     */
    private ByteBuffer keptInput;
    private boolean freed;
    /** Commands admitted in the current turn, a resumed parked command included. */
    private int admittedThisTurn;
    /** Bytes read from the socket in the current turn. */
    private int readThisTurn;
    /** The turn's command budget was used up with input left: served again next turn. */
    private boolean budgetUsedUp;

    // Writing; loop thread only. Positions count bytes in this connection's reply stream.
    /** Bytes the socket did not take last time; written first. */
    private byte[] carry;
    /** A long reply being copied a slice at a time. */
    private Large large;
    /** A reply taken from the outbound queue that did not fit in the staging buffer. */
    private Reply held;
    /** Replies whose bytes are not all written yet, with the stream position of their last byte. */
    private final ArrayDeque<Pending> unwritten = new ArrayDeque<>();
    private long queuedPosition;
    private long writtenPosition;
    private boolean writeBlocked;
    /** More to write than the last turn finished. */
    private boolean moreToWrite;
    /** Set when a reply that closes the connection was queued: why it closes once written. */
    private String closeAfterWritten;

    private record Pending(ConnectionTicket ticket, long end) {
    }

    private static final class Parked {
        final Command command;
        final long bytes;
        final ConnectionTicket ticket;
        final String protocolError;
        Stage stage;
        Credits.Request request;

        Parked(Command command, long bytes, ConnectionTicket ticket, Stage stage, String protocolError) {
            this.command = command;
            this.bytes = bytes;
            this.ticket = ticket;
            this.stage = stage;
            this.protocolError = protocolError;
        }
    }

    /** A long reply as up to three arrays, copied into the staging buffer a slice at a time. */
    private static final class Large {
        final byte[][] parts;
        int part;
        int offset;

        Large(byte[]... parts) {
            this.parts = parts;
        }

        static Large of(Result result) {
            if (result instanceof Result.Bulk b) {
                return new Large(ReplyCodec.bulkHeader(b.value().length), b.value(), new byte[] {'\r', '\n'});
            }
            return new Large(ReplyCodec.encode(result));
        }

        /** Copies as much as fits; true when the whole reply has been copied. */
        boolean copyInto(ByteBuffer out) {
            while (part < parts.length && out.hasRemaining()) {
                byte[] p = parts[part];
                int n = Math.min(out.remaining(), p.length - offset);
                out.put(p, offset, n);
                offset += n;
                if (offset == p.length) {
                    part++;
                    offset = 0;
                }
            }
            return part == parts.length;
        }
    }

    LoopConnection(long id, SocketChannel channel, StrataServer server, EventLoop loop) {
        super(id, channel, server);
        this.loop = loop;
    }

    @Override
    public AtomicBoolean queued() {
        return queued;
    }

    @Override
    void start() {
        loop.wakeups.post(() -> loop.register(this));
    }

    @Override
    void wake() {
        loop.wakeups.signal(this);
    }

    @Override
    boolean waitsForConnectionCredit() {
        return parkedForConnectionCredit;
    }

    @Override
    void stopAdmitting() {
        loop.wakeups.post(this::admissionStop);
    }

    @Override
    void awaitAdmissionStopped(Duration limit) throws InterruptedException {
        loop.await(admissionStopped, limit);
    }

    // ---- the loop thread

    /** One service: admission and reading, then writing, then the end check and the interest set. */
    void serve() {
        if (freed) {
            return;
        }
        admittedThisTurn = 0;
        readThisTurn = 0;
        budgetUsedUp = false;
        if (!isClosed()) {
            admitAndRead();
        }
        if (!isClosed()) {
            writeTurn();
        }
        if (isClosed()) {
            discardAll();
        }
        if (finishIfDone()) {
            return;
        }
        watchStall();
        updateInterest();
        if (budgetUsedUp && keptInput != null && parked == null && state == State.READING) {
            loop.serveNextTurn(this); // after every other ready connection; OP_READ stays off meanwhile
        }
    }

    private void admissionStop() {
        if (state != State.ADMISSION_STOPPED) {
            state = State.ADMISSION_STOPPED;
            credits.close();
            server.credits.wake(credits);
            abandonParked();
            keptInput = null;
        }
        admissionStopped.complete(null);
        loop.service(this);
        if (!freed && !isClosed()) {
            updateInterest();
        }
    }

    /** Shutdown or close: a command not yet admitted never executes; what its ticket holds comes back. */
    private void abandonParked() {
        Parked p = parked;
        if (p == null) {
            return;
        }
        parked = null;
        parkedForConnectionCredit = false;
        if (p.request != null) {
            p.request.cancel();
        }
        p.ticket.abandoned();
    }

    private void admitAndRead() {
        if (parked != null) {
            if (!advance(parked)) {
                return;
            }
            parked = null;
        }
        if (keptInput != null) {
            ByteBuffer kept = keptInput;
            keptInput = null;
            parse(kept);
            if (parked != null || keptInput != null || state != State.READING || isClosed()) {
                return; // nothing new is read while older input is kept
            }
        }
        if (state == State.INPUT_ENDED) {
            long look = credits.checkEnd();
            if (look == ConnectionCredits.LOOK_STALLED) {
                stalled();
            } else {
                setStallDeadline(look);
            }
            return;
        }
        if (state != State.READING || !readable) {
            return;
        }
        readable = false;
        ByteBuffer in = loop.input;
        in.clear();
        int n;
        try {
            n = channel.read(in);
        } catch (IOException e) {
            // Closed even during shutdown: left open, the failing socket would keep OP_READ on and spin.
            close("read error: " + e.getMessage());
            return;
        }
        if (n < 0) {
            endOfInput();
            return;
        }
        readThisTurn += n;
        if (readThisTurn > mostReadInOneTurn) {
            mostReadInOneTurn = readThisTurn;
        }
        in.flip();
        parse(in);
    }

    /**
     * End of input means no more commands (ADR-002, section 6): a partial command is dropped (it was
     * never admitted); every reply is still written, then the connection closes; the stall rule
     * applies meanwhile.
     */
    private void endOfInput() {
        inputEnded = true;
        state = State.INPUT_ENDED;
        long look = credits.checkEnd();
        if (look == ConnectionCredits.LOOK_STALLED) {
            stalled();
        } else {
            setStallDeadline(look);
        }
    }

    /**
     * Parses and admits commands from {@code in} until it is used up, a command parks, or the turn's
     * command budget is used up. What is left is kept: copied if {@code in} is the loop's shared
     * buffer, otherwise {@code in} itself is kept, its position moved past what was parsed.
     */
    private void parse(ByteBuffer in) {
        while (state == State.READING && parked == null && !isClosed()) {
            if (admittedThisTurn >= server.config.loopCommandsPerTurn() && in.hasRemaining()) {
                budgetUsedUp = true;
                break;
            }
            RespValue value;
            try {
                value = parser.next(in);
            } catch (RespProtocolException e) {
                state = State.LAST_COMMAND;
                startAdmission(new Command.Reject("ERR Protocol error: " + e.reason(), true), parser.offset() - consumed,
                        e.reason());
                break;
            }
            if (value == null) {
                return; // used up: nothing to keep
            }
            long bytes = parser.offset() - consumed;
            consumed = parser.offset();
            Command command = CommandCodec.decode(value);
            if (command instanceof Command.Quit) {
                state = State.LAST_COMMAND; // nothing after QUIT is read (ADR-002, section 6)
            }
            startAdmission(command, bytes, null);
        }
        if ((parked != null || budgetUsedUp) && state == State.READING && in.hasRemaining()) {
            if (in == loop.input) {
                keptBytesCopied += in.remaining();
                ByteBuffer kept = ByteBuffer.allocate(in.remaining());
                kept.put(in).flip();
                keptInput = kept;
            } else {
                keptInput = in;
            }
        }
    }

    private void startAdmission(Command command, long bytes, String protocolError) {
        ConnectionTicket ticket = new ConnectionTicket(this, command);
        Parked p;
        if (protocolError != null) {
            // The connection's last command: admitted past the connection's limits, counted like any other.
            credits.acquireAlways(bytes);
            ticket.tookCommand(bytes);
            p = new Parked(command, bytes, ticket, Stage.INBOX, protocolError);
        } else {
            p = new Parked(command, bytes, ticket, Stage.CONNECTION, null);
        }
        if (!advance(p)) {
            parked = p;
        }
    }

    /**
     * Takes the parked command's credits from its stage on, and submits it. True when it is done
     * (submitted, or dropped with its credit returned); false while it still waits.
     */
    private boolean advance(Parked p) {
        if (p.stage == Stage.CONNECTION) {
            long look = credits.tryAcquire(p.bytes);
            if (look == ConnectionCredits.LOOK_CLOSED) {
                parkedForConnectionCredit = false;
                setStallDeadline(NO_DEADLINE);
                return true;
            }
            if (look == ConnectionCredits.LOOK_STALLED) {
                parkedForConnectionCredit = false;
                setStallDeadline(NO_DEADLINE);
                stalled();
                return true;
            }
            if (look != ConnectionCredits.LOOK_ADMITTED) {
                parkedForConnectionCredit = true;
                setStallDeadline(look);
                return false;
            }
            parkedForConnectionCredit = false;
            setStallDeadline(NO_DEADLINE);
            p.ticket.tookCommand(p.bytes);
            p.stage = p.command.writeClass() ? Stage.PENDING_WRITE : Stage.INBOX;
        }
        if (p.stage == Stage.PENDING_WRITE) {
            if (p.request == null) {
                p.request = server.credits.requestPendingWrite(Math.min(CommandCodec.writeCredit(p.command, p.bytes),
                        server.config.pendingWriteBytes()), credits,
                        this::wake);
            }
            switch (p.request.poll()) {
                case WAITING -> {
                    return false;
                }
                case CLOSED -> {
                    p.request = null;
                    p.ticket.abandoned();
                    return true;
                }
                case GRANTED -> {
                    p.ticket.tookPendingWrite(p.request.amount());
                    p.request = null;
                    p.stage = Stage.INBOX;
                }
            }
        }
        if (p.request == null) {
            p.request = server.credits.requestInbox(credits, this::wake);
        }
        switch (p.request.poll()) {
            case WAITING -> {
                return false;
            }
            case CLOSED -> {
                p.request = null;
                p.ticket.abandoned();
                if (p.protocolError != null && !server.isShuttingDown()) {
                    close("protocol error: " + p.protocolError);
                }
                return true;
            }
            case GRANTED -> {
                p.request = null;
                p.ticket.tookInbox();
            }
        }
        if (++admittedThisTurn > mostAdmittedInOneTurn) {
            mostAdmittedInOneTurn = admittedThisTurn;
        }
        try {
            server.executor.submit(session, p.command, p.ticket);
        } catch (IllegalStateException stopped) {
            p.ticket.abandoned(); // the executor stopped: this command never runs
            if (p.protocolError != null && !server.isShuttingDown()) {
                close("protocol error: " + p.protocolError);
            }
        }
        return true;
    }

    private void setStallDeadline(long look) {
        stallDeadline = look >= 0 && look != ConnectionCredits.WAIT_UNTIMED ? System.nanoTime() + look : NO_DEADLINE;
    }

    private void watchStall() {
        loop.watchStall(this, stallDeadline != NO_DEADLINE);
    }

    // ---- writing

    /**
     * Fills the shared staging buffer up to the budget (64 KiB, and at most
     * {@link ServerConfig#loopRepliesPerTurn()} replies taken from the outbound queue) and writes it once.
     */
    private void writeTurn() {
        ByteBuffer out = loop.staging;
        out.clear();
        if (carry != null) {
            out.put(carry);
            carry = null;
        }
        int replies = 0;
        boolean replyBudgetUsedUp = false;
        while (out.hasRemaining()) {
            if (large != null) {
                if (large.copyInto(out)) {
                    large = null;
                }
                continue;
            }
            if (closeAfterWritten != null) {
                break;
            }
            if (replies == server.config.loopRepliesPerTurn()) {
                replyBudgetUsedUp = true; // more may be waiting: OP_WRITE stays on, served next turn
                break;
            }
            Reply reply = held;
            held = null;
            if (reply == null) {
                reply = session.pollReleased();
                if (reply == null) {
                    break;
                }
                server.observer.replied(id, ((ConnectionTicket) reply.ticket()).command, reply);
            }
            replies++;
            Result result = reply.result();
            long length = ReplyCodec.encodedLength(result);
            if (length > EventLoop.LARGE_REPLY) {
                large = Large.of(result);
            } else if (length > out.remaining()) {
                held = reply; // next turn
                break;
            } else {
                ReplyCodec.encode(result, out);
            }
            queuedPosition += length;
            unwritten.addLast(new Pending((ConnectionTicket) reply.ticket(), queuedPosition));
            if (reply.closeConnection()) {
                closeAfterWritten = ((ConnectionTicket) reply.ticket()).command instanceof Command.Quit ? "QUIT"
                        : "after the protocol error reply";
            }
        }
        if (replies > mostRepliesInOneTurn) {
            mostRepliesInOneTurn = replies;
        }
        boolean filled = !out.hasRemaining();
        out.flip();
        if (out.hasRemaining()) {
            int n;
            try {
                n = channel.write(out);
            } catch (IOException e) {
                if (writeBlocked) {
                    writeBlocked = false;
                    credits.writeEnded();
                }
                close("write error: " + e.getMessage());
                return;
            }
            if (n > 0) {
                writtenPosition += n;
                credits.outputProgress();
                Pending head;
                while ((head = unwritten.peekFirst()) != null && head.end() <= writtenPosition) {
                    unwritten.removeFirst();
                    head.ticket().outputDone();
                }
            }
            if (out.hasRemaining()) {
                carry = new byte[out.remaining()];
                out.get(carry);
                if (!writeBlocked) {
                    writeBlocked = true;
                    credits.writeStarted(); // the socket is not accepting: the stall timer may run
                }
            } else if (writeBlocked) {
                writeBlocked = false;
                credits.writeEnded();
            }
        }
        moreToWrite = carry != null || large != null || held != null || filled || replyBudgetUsedUp;
        if (closeAfterWritten != null && !moreToWrite && unwritten.isEmpty()) {
            close(closeAfterWritten);
        }
    }

    /** Closed: every reply still here or still released is discarded and its output credit returned. */
    private void discardAll() {
        abandonParked();
        keptInput = null;
        carry = null;
        large = null;
        moreToWrite = false;
        setStallDeadline(NO_DEADLINE);
        if (writeBlocked) {
            writeBlocked = false;
            credits.writeEnded();
        }
        Pending p;
        while ((p = unwritten.pollFirst()) != null) {
            p.ticket().outputDone();
        }
        if (held != null) {
            ((ConnectionTicket) held.ticket()).outputDone();
            held = null;
        }
        Reply reply;
        while ((reply = session.pollReleased()) != null) {
            ConnectionTicket t = (ConnectionTicket) reply.ticket();
            server.observer.replied(id, t.command, reply);
            t.outputDone();
        }
    }

    /**
     * The connection's end: it is closed, the client ended its input, or the executor has stopped
     * at shutdown; and every admitted command's reply has been released and written or discarded.
     * Then it closes (if it has not), its credits must all be back, and its state is freed.
     */
    private boolean finishIfDone() {
        if (!isClosed() && !server.isExecutorStopped() && !inputEnded) {
            return false;
        }
        if (parked != null) {
            return false;
        }
        // The executor delivers a reply before its ticket returns the command, so once the count
        // is zero every reply is already in the outbound queue.
        if (credits.snapshot().commands() != 0) {
            return false;
        }
        if (!isClosed()) {
            if (moreToWrite || !unwritten.isEmpty()) {
                return false;
            }
            Reply late = session.pollReleased();
            if (late != null) {
                server.observer.replied(id, ((ConnectionTicket) late.ticket()).command, late);
                held = late;
                moreToWrite = true; // written next turn, within that turn's budget
                return false;
            }
            close(inputEnded ? "the client ended its input and every reply was written" : "server shutdown");
        }
        discardAll();
        freed = true;
        loop.forget(this);
        freed();
        return true;
    }

    private void updateInterest() {
        if (isClosed() || key == null || !key.isValid()) {
            return;
        }
        int ops = 0;
        if (state == State.READING && parked == null && keptInput == null) {
            ops |= SelectionKey.OP_READ;
        }
        if (moreToWrite) {
            ops |= SelectionKey.OP_WRITE;
        }
        if (key.interestOps() != ops) {
            key.interestOps(ops);
        }
    }
}
