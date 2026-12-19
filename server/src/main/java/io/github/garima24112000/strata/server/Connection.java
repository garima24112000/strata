package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.engine.Session;
import io.github.garima24112000.strata.protocol.RespLimits;
import io.github.garima24112000.strata.protocol.RespParser;
import io.github.garima24112000.strata.protocol.RespProtocolException;
import io.github.garima24112000.strata.protocol.RespValue;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * One client connection of the virtual-thread server (ADR-002): a reader thread that parses,
 * decodes and admits commands, and a writer thread that encodes and writes released replies.
 */
final class Connection {
    /** ADR-002, section 2: the connection's input buffer. */
    static final int INPUT_BUFFER = 16 * 1024;
    /** Small replies are gathered in this buffer and written together. */
    static final int OUTPUT_BUFFER = 64 * 1024;
    /** A bulk reply larger than this is written from its own array, without a copy. */
    static final int LARGE_BULK = 16 * 1024;
    /** Writes are cut into pieces of this size, so the stall timer sees progress during a large reply. */
    static final int WRITE_PIECE = 64 * 1024;

    final long id;
    final StrataServer server;
    final ConnectionCredits credits;
    final Session session;
    /** Commands executed (for tests that wait for the executor to reach a point). */
    final AtomicLong executed = new AtomicLong();
    private final SocketChannel channel;
    private final AtomicBoolean closed = new AtomicBoolean();
    /**
     * Set before the writer is unparked. The writer parks only while it is clear: blocking socket
     * writes and lock waits park the thread too and can consume the unpark permit, so the permit
     * alone would lose wake-ups (journal, step 2.3).
     */
    private final AtomicBoolean wakeRequested = new AtomicBoolean();
    private volatile Thread reader;
    private volatile boolean inputEnded;
    private volatile Thread writer;

    Connection(long id, SocketChannel channel, StrataServer server) {
        this.id = id;
        this.channel = channel;
        this.server = server;
        ServerConfig c = server.config;
        this.credits = new ConnectionCredits(c.maxUnansweredCommands(), c.maxUnansweredRequestBytes(), c.outputSoftLimit(),
                c.stallTime());
        this.session = server.executor.openSession(this::wakeWriter);
    }

    void start() {
        writer = Thread.ofVirtual().name("strata-writer-" + id).start(this::writeLoop);
        reader = Thread.ofVirtual().name("strata-reader-" + id).start(this::readLoop);
    }

    /** Whether the reader saw end of input (tests). */
    boolean inputEnded() {
        return inputEnded;
    }

    boolean isClosed() {
        return closed.get();
    }

    void wakeWriter() {
        wakeRequested.set(true);
        Thread w = writer;
        if (w != null) {
            LockSupport.unpark(w);
        }
    }

    /**
     * Closes the socket and gives back the connection's place (ADR-002, section 6). Admitted
     * commands still execute; the writer discards their replies and frees the connection's state
     * when the last one is released. Once only; any thread.
     */
    void close(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        server.log.info("connection " + id + " closed: " + reason);
        try {
            channel.close();
        } catch (IOException e) {
            server.log.warn("connection " + id + ": error while closing the socket: " + e.getMessage());
        }
        credits.close();
        server.credits.wake(credits);
        server.credits.releaseConnection();
        wakeWriter();
    }

    /** Shutdown (a): no more reading or admitting; the socket stays open for the replies. */
    void stopReading() {
        credits.close();
        server.credits.wake(credits);
        try {
            channel.shutdownInput();
        } catch (IOException e) {
            // already closed: the reader ends anyway
        }
    }

    void joinReader(Duration limit) throws InterruptedException {
        Thread r = reader;
        if (r != null && !limit.isNegative()) {
            r.join(limit);
        }
    }

    // ---- reader

    private void readLoop() {
        ByteBuffer in = ByteBuffer.allocate(INPUT_BUFFER).flip();
        RespParser parser = RespParser.forRequests(RespLimits.defaults());
        long consumed = 0;
        try {
            while (!closed.get()) {
                RespValue value;
                try {
                    value = parser.next(in);
                } catch (RespProtocolException e) {
                    admitProtocolError(e, parser.offset() - consumed);
                    return;
                }
                if (value == null) {
                    in.clear();
                    int n = channel.read(in);
                    in.flip();
                    if (n < 0) {
                        if (!server.isShuttingDown()) {
                            endOfInput();
                        }
                        return;
                    }
                    continue;
                }
                long bytes = parser.offset() - consumed;
                consumed = parser.offset();
                Command command = CommandCodec.decode(value);
                if (!admit(command, bytes) || command instanceof Command.Quit) {
                    return; // nothing after QUIT is read (ADR-002, section 6)
                }
            }
        } catch (ClosedChannelException e) {
            // closed by the writer, the stall rule or shutdown
        } catch (IOException e) {
            if (!server.isShuttingDown()) {
                close("read error: " + e.getMessage());
            }
        } catch (InterruptedException e) {
            close("reader interrupted");
        } catch (Throwable bug) {
            server.fatal(bug);
        }
    }

    /**
     * End of input means no more commands (ADR-002, section 6): what was admitted still executes
     * and its replies are written; the writer closes the connection after the last one. A partial
     * command is dropped; it was never admitted. Meanwhile the stall rule still applies.
     */
    private void endOfInput() throws InterruptedException {
        inputEnded = true;
        wakeWriter();
        if (credits.awaitEnd() == ConnectionCredits.Admission.STALLED) {
            stalled();
        }
    }

    private void stalled() {
        ConnectionCredits.Snapshot s = credits.snapshot();
        String reason = "stall rule: reading stopped by the output limit and no reply bytes accepted for "
                + server.config.stallTime().toMillis() + " ms (counted output " + s.output() + " bytes, "
                + s.commands() + " unanswered commands)";
        server.log.warn("connection " + id + ": " + reason);
        close(reason);
    }

    /**
     * Takes the command's credits in ADR-002's order (the connection's, then pending-write for a
     * write-class command, then an inbox slot) and submits it. False if the connection or the server
     * stopped admitting; whatever was taken has then been returned.
     */
    private boolean admit(Command command, long bytes) throws InterruptedException {
        ConnectionTicket ticket = new ConnectionTicket(this, command);
        ConnectionCredits.Admission admission = credits.acquire(bytes);
        if (admission == ConnectionCredits.Admission.STALLED) {
            stalled();
            return false;
        }
        if (admission == ConnectionCredits.Admission.CLOSED) {
            return false;
        }
        ticket.tookCommand(bytes);
        if (command.writeClass()) {
            long credit = Math.min(bytes, server.config.pendingWriteBytes());
            if (!server.credits.acquirePendingWrite(credit, credits)) {
                ticket.abandoned();
                return false;
            }
            ticket.tookPendingWrite(credit);
        }
        return takeInboxAndSubmit(command, ticket);
    }

    /**
     * The protocol error becomes the connection's last command (ADR-002, section 6): admitted even
     * at the connection's limits, but counted like any other.
     */
    private void admitProtocolError(RespProtocolException e, long bytes) throws InterruptedException {
        Command command = new Command.Reject("ERR Protocol error: " + e.reason(), true);
        ConnectionTicket ticket = new ConnectionTicket(this, command);
        credits.acquireAlways(bytes);
        ticket.tookCommand(bytes);
        if (!takeInboxAndSubmit(command, ticket) && !server.isShuttingDown()) {
            close("protocol error: " + e.reason());
        }
    }

    private boolean takeInboxAndSubmit(Command command, ConnectionTicket ticket) throws InterruptedException {
        if (!server.credits.acquireInbox(credits)) {
            ticket.abandoned();
            return false;
        }
        ticket.tookInbox();
        try {
            server.executor.submit(session, command, ticket);
            return true;
        } catch (IllegalStateException stopped) {
            ticket.abandoned(); // the executor stopped: this command never runs
            return false;
        }
    }

    // ---- writer

    private void writeLoop() {
        ByteBuffer buffer = ByteBuffer.allocate(OUTPUT_BUFFER);
        List<ConnectionTicket> buffered = new ArrayList<>();
        try {
            while (true) {
                wakeRequested.set(false); // cleared before looking: a later wake-up sets it again
                Reply reply;
                while ((reply = session.pollReleased()) != null) {
                    write(reply, buffer, buffered);
                }
                flush(buffer, buffered);
                if (finished()) {
                    return;
                }
                while (!wakeRequested.get()) {
                    LockSupport.park(this);
                }
            }
        } catch (Throwable bug) {
            server.fatal(bug);
        }
    }

    private void write(Reply reply, ByteBuffer buffer, List<ConnectionTicket> buffered) {
        ConnectionTicket ticket = (ConnectionTicket) reply.ticket();
        server.observer.replied(id, ticket.command, reply);
        if (closed.get()) {
            ticket.outputDone(); // discarded: the client is gone
            return;
        }
        try {
            Result result = reply.result();
            if (ReplyCodec.isLargeBulk(result, LARGE_BULK)) {
                flush(buffer, buffered);
                Result.Bulk bulk = (Result.Bulk) result;
                writeAll(ByteBuffer.wrap(ReplyCodec.bulkHeader(bulk.value().length)));
                writeAll(ByteBuffer.wrap(bulk.value()).asReadOnlyBuffer());
                writeAll(ReplyCodec.crlf());
                ticket.outputDone();
            } else {
                if (ReplyCodec.encodedLength(result) > buffer.remaining()) {
                    flush(buffer, buffered);
                }
                ReplyCodec.encode(result, buffer);
                buffered.add(ticket);
            }
            if (reply.closeConnection()) {
                flush(buffer, buffered);
                close(ticket.command instanceof Command.Quit ? "QUIT" : "after the protocol error reply");
            }
        } catch (IOException e) {
            ticket.outputDone();
            discard(buffer, buffered);
            close("write error: " + e.getMessage());
        }
    }

    /** Writes what is buffered, then returns those replies' output credit. */
    private void flush(ByteBuffer buffer, List<ConnectionTicket> buffered) {
        if (buffer.position() == 0) {
            return;
        }
        if (closed.get()) {
            discard(buffer, buffered);
            return;
        }
        buffer.flip();
        try {
            writeAll(buffer);
        } catch (IOException e) {
            discard(buffer, buffered);
            close("write error: " + e.getMessage());
            return;
        }
        buffer.clear();
        for (ConnectionTicket t : buffered) {
            t.outputDone();
        }
        buffered.clear();
    }

    private static void discard(ByteBuffer buffer, List<ConnectionTicket> buffered) {
        buffer.clear();
        for (ConnectionTicket t : buffered) {
            t.outputDone();
        }
        buffered.clear();
    }

    /**
     * Blocking write in pieces; each piece the socket accepts restarts the stall timer, which runs
     * only while a write is under way (ADR-002, section 4).
     */
    private void writeAll(ByteBuffer source) throws IOException {
        credits.writeStarted();
        try {
            while (source.hasRemaining()) {
                ByteBuffer piece = source.duplicate();
                piece.limit(Math.min(source.limit(), source.position() + WRITE_PIECE));
                int n = channel.write(piece);
                source.position(source.position() + n);
                credits.outputProgress();
            }
        } finally {
            credits.writeEnded();
        }
    }

    /**
     * The writer's end: the connection is closed, the client ended its input, or the executor has
     * stopped at shutdown; and every admitted command's reply has been released and written or
     * discarded. Then the connection's credits must all be back, and its state is freed.
     */
    private boolean finished() {
        boolean shutdown = server.isExecutorStopped();
        if (!closed.get() && !shutdown && !inputEnded) {
            return false;
        }
        // The executor delivers a reply before its ticket returns the command, so once the count
        // is zero every reply is already in the outbound queue.
        if (credits.snapshot().commands() != 0) {
            return false;
        }
        Reply late = session.pollReleased();
        if (late != null) {
            ByteBuffer buffer = ByteBuffer.allocate(OUTPUT_BUFFER);
            List<ConnectionTicket> buffered = new ArrayList<>();
            write(late, buffer, buffered);
            flush(buffer, buffered);
            return false;
        }
        if (!closed.get()) {
            close(inputEnded ? "the client ended its input and every reply was written" : "server shutdown");
        }
        ConnectionCredits.Snapshot left = credits.snapshot();
        if (left.commands() != 0 || left.requestBytes() != 0 || left.output() != 0) {
            throw new CreditViolation("connection " + id + " ended holding credit: " + left);
        }
        server.deregister(this);
        return true;
    }
}
