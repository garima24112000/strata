package io.github.garima24112000.strata.engine;

/**
 * Where writes go to be committed (ADR-003, section 8). The production stage writes the
 * log ({@link DurableLog}); {@code --durability none} commits at once and persists nothing ({@link ImmediateCommitStage}).
 *
 * <p>Contract, checked for every implementation by one shared test:
 * <ol>
 *   <li>{@code committedThrough} values strictly increase.
 *   <li>{@code committedThrough(s)} only for s at most the highest seq submitted.
 *   <li>{@code failedFrom(F)} at most once, with F equal to the last committed report plus 1;
 *       nothing is reported after it.
 *   <li>{@link #submit} never blocks and never calls the listener on the caller's thread.
 *   <li>If every record can be committed, every submitted record is eventually reported.
 * </ol>
 */
public interface CommitStage extends AutoCloseable {

    /** Called once, before the first {@link #submit}. */
    void start(CommitListener listener);

    /** Executor thread only. Records arrive in seq order with no gaps. Never blocks. */
    void submit(CommitRecord record);

    /**
     * Called after the executor's last submit (shutdown, ADR-002, section 6). Commits or fails what
     * was submitted, then returns.
     */
    @Override
    void close();

    /**
     * The log behind this stage, for {@code INFO}; null if a restart loses every write. Called on the executor thread, so it
     * takes a short lock at most.
     */
    default LogInfo logInfo() {
        return null;
    }
}
