package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.engine.Ticket;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The credits one admitted command holds (ADR-002, section 4). Each amount is returned by taking
 * it and setting it to zero in one step, so every credit returns exactly once whichever path
 * returns it, and a second return of the same credit returns nothing.
 */
final class ConnectionTicket implements Ticket {
    final Connection connection;
    final Command command;
    private final AtomicLong inbox = new AtomicLong();
    private final AtomicLong pendingWrite = new AtomicLong();
    private final AtomicLong commandCount = new AtomicLong();
    private final AtomicLong requestBytes = new AtomicLong();
    private final AtomicLong output = new AtomicLong();

    ConnectionTicket(Connection connection, Command command) {
        this.connection = connection;
        this.command = command;
    }

    // ---- taken by the reader during admission

    void tookCommand(long bytes) {
        commandCount.set(1);
        requestBytes.set(bytes);
    }

    void tookPendingWrite(long bytes) {
        pendingWrite.set(bytes);
    }

    void tookInbox() {
        inbox.set(1);
    }

    // ---- returned (Ticket calls come on the executor thread)

    @Override
    public void taken() {
        connection.server.credits.releaseInbox(inbox.getAndSet(0));
    }

    @Override
    public void executed(Result result, long stagedBytes) {
        long counted = ReplyCodec.payloadLength(result) + connection.server.config.replyOverhead();
        output.addAndGet(counted);
        connection.credits.addOutput(counted);
        // Keep pending-write credit for the staged write only; never more than was taken (ADR-002,
        // section 4, the note for Section 4).
        long held;
        long keep;
        do {
            held = pendingWrite.get();
            keep = Math.min(stagedBytes, held);
        } while (!pendingWrite.compareAndSet(held, keep));
        connection.server.credits.releasePendingWrite(held - keep);
        connection.executed.incrementAndGet();
    }

    @Override
    public void settled() {
        connection.server.credits.releasePendingWrite(pendingWrite.getAndSet(0));
    }

    @Override
    public void released() {
        connection.credits.releaseCommand(commandCount.getAndSet(0), requestBytes.getAndSet(0));
    }

    /** Writer: the reply's bytes were accepted by the socket, or discarded. */
    void outputDone() {
        connection.credits.releaseOutput(output.getAndSet(0));
    }

    /** Everything still held comes back: the executor died, or admission stopped halfway. */
    @Override
    public void abandoned() {
        taken();
        settled();
        released();
        outputDone();
        connection.wakeWriter();
    }
}
