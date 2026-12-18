package io.github.garima24112000.strata.engine;

/**
 * Receives a commit stage's reports (ADR-003, section 8). Implemented by the executor. Called on
 * the stage's thread, or on the thread of a test or console control; must not block: it only posts
 * to the executor's control inbox.
 */
public interface CommitListener {

    /** Every record with seq at most {@code seq} is committed. Values strictly increase. */
    void committedThrough(long seq);

    /**
     * Committing {@code seq} failed; it and every later record will never be committed. Reported at
     * most once, with {@code seq} equal to the last {@link #committedThrough} value plus 1, and
     * followed by no other report.
     */
    void failedFrom(long seq, Throwable cause);
}
