package io.github.garima24112000.strata.engine;

/**
 * One admitted command, as the connection layer tracks it: the engine reports each step of the
 * command's life, so that every credit taken for it is returned exactly once (ADR-002, section 4).
 *
 * <p>Every method is called on the executor thread, at most once per ticket, and must return at
 * once without blocking. For one ticket the calls come in this order:
 * <ol>
 *   <li>{@link #taken}: the executor took the command from its inbox;
 *   <li>{@link #executed}: the command executed and its reply's slot was filled (held or not);
 *   <li>{@link #settled}: only for a write that got a seq: it committed, or a failure discarded it;
 *   <li>{@link #released}: the reply gate released the reply (after {@code settled} for a write).
 * </ol>
 * If the executor dies, {@link #abandoned} is called for every ticket it has not finished, in
 * place of the calls still missing, and may follow any of them. Implementations make each return
 * idempotent, because {@code abandoned} may also come from the connection layer itself.
 *
 * <p>If a method throws, the executor completes the step it is in (its own state is never left
 * half-updated), then stops as for any bug: the server must not run on with wrong credit counts
 * (ADR-002, section 4).
 */
public interface Ticket {

    /** A ticket that tracks nothing, for callers without credits (engine tests). */
    Ticket NONE = new Ticket() {
    };

    /** The executor took the command from its inbox. */
    default void taken() {
    }

    /**
     * The command executed. {@code result} is what its slot holds now (a held reply may still
     * become an error if a failure comes first). {@code stagedBytes} is the pending-write
     * credit the write holds from now until it is settled ({@link CommitRecord#bytes}), or 0 if the command got no seq (a read, a write that changed
     * nothing, a rejected write).
     */
    default void executed(Result result, long stagedBytes) {
    }

    /** The command's write committed, or was discarded by a failure. Only for writes with a seq. */
    default void settled() {
    }

    /** The reply gate released the command's reply to the outbound queue. */
    default void released() {
    }

    /** The executor died before finishing this command. */
    default void abandoned() {
    }
}
