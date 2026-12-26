package io.github.garima24112000.strata.engine;

import java.nio.charset.StandardCharsets;

/**
 * What the executor knows for {@code INFO} (ADR-010, section 7), read at the command's position. Keys
 * are counted in committed state only: a pending write shows in {@code pendingWrites} and nowhere else.
 *
 * @param lastAssigned L, the highest seq assigned
 * @param commitPoint C: every write with seq at most this is committed
 * @param pendingWrites writes with a seq that are neither committed nor failed
 * @param failurePoint F, the first seq that failed, or 0 if none has
 * @param keys committed entries, those expired and not yet removed included
 * @param expires committed entries that have an expiry
 * @param expiredKeys expired entries removed since the start
 * @param commandsProcessed commands executed since the start, before this one. Requests refused without being
 *     executed are not counted: an unknown command, a bad argument, a write in read-only mode
 */
public record EngineInfo(long lastAssigned, long commitPoint, int pendingWrites, long failurePoint, int keys,
        int expires, long expiredKeys, long commandsProcessed, long memtableBytes) {

    /**
     * Turns {@code INFO} into its reply's text. Called on the executor thread, so it must not wait
     * for anything.
     */
    @FunctionalInterface
    public interface Text {
        /** An engine without a server around it: its own fields, whatever the sections. */
        Text ENGINE_ONLY = (command, engine) -> engine.toString().getBytes(StandardCharsets.UTF_8);

        byte[] of(Command.Info command, EngineInfo engine);
    }
}
