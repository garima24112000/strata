package io.github.garima24112000.strata.server;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Whether and where writes are kept (ADR-004).
 *
 * @param durability when a write is acknowledged
 * @param directory the log's directory, created if it is missing; not used with {@link Durability#NONE}
 * @param maxLogBytes at this size the log accepts no more writes (ADR-004, section 9)
 */
public record Persistence(Durability durability, Path directory, long maxLogBytes) {

    /** The levels of {@code --durability}. */
    public enum Durability {
        /** A write is acknowledged once its log record is synced. */
        ALWAYS,
        /** Nothing is kept: a restart loses every write. */
        NONE,
    }

    /** {@code always}, in {@code strata-data} in the working directory, at most 8 GiB. */
    public static final Persistence DEFAULT = new Persistence(Durability.ALWAYS, Path.of("strata-data"), 8L << 30);

    public Persistence {
        Objects.requireNonNull(durability, "durability");
        Objects.requireNonNull(directory, "directory");
        if (maxLogBytes <= 0) {
            throw new IllegalArgumentException("the log limit must be positive: " + maxLogBytes);
        }
    }

    public Persistence withDurability(Durability v) {
        return new Persistence(v, directory, maxLogBytes);
    }

    public Persistence withDirectory(Path v) {
        return new Persistence(durability, v, maxLogBytes);
    }

    public Persistence withMaxLogBytes(long v) {
        return new Persistence(durability, directory, v);
    }
}
