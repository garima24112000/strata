package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.DurableLog;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Whether and where writes are kept (ADR-004).
 *
 * @param durability when a write is acknowledged
 * @param directory the log's directory, created if it is missing; not used with {@link Durability#NONE}
 * @param maxDiskBytes when log files and tables together have this size, no more writes are accepted (ADR-011, section 9)
 * @param segmentBytes when a new log file starts. {@link Main} has no option for it: only the crash harness sets it, so that its
 *     kills also hit the creation of a file
 */
public record Persistence(Durability durability, Path directory, long maxDiskBytes, long segmentBytes) {

    /** The levels of {@code --durability}. */
    public enum Durability {
        /** A write is acknowledged once its log record is synced. */
        ALWAYS,
        /**
         * A write is acknowledged once its log record is written, and synced about a second later. A power failure can lose a
         * limited number of bytes of acknowledged writes (ADR-004, section 6).
         */
        EVERYSEC,
        /** Nothing is kept: a restart loses every write. */
        NONE,
    }

    /** {@code always}, in {@code strata-data} in the working directory, at most 8 GiB. */
    public static final Persistence DEFAULT = new Persistence(Durability.ALWAYS, Path.of("strata-data"), 8L << 30,
            DurableLog.DEFAULT_SEGMENT_BYTES);

    public Persistence {
        Objects.requireNonNull(durability, "durability");
        Objects.requireNonNull(directory, "directory");
        if (maxDiskBytes <= 0) {
            throw new IllegalArgumentException("the disk limit must be positive: " + maxDiskBytes);
        }
    }

    public Persistence withDurability(Durability v) {
        return new Persistence(v, directory, maxDiskBytes, segmentBytes);
    }

    public Persistence withDirectory(Path v) {
        return new Persistence(durability, v, maxDiskBytes, segmentBytes);
    }

    public Persistence withMaxDiskBytes(long v) {
        return new Persistence(durability, directory, v, segmentBytes);
    }

    /** Tests only. */
    Persistence withSegmentBytes(long v) {
        return new Persistence(durability, directory, maxDiskBytes, v);
    }
}
