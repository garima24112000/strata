package io.github.garima24112000.strata.engine;

import java.util.List;

/**
 * One write handed to the commit stage: its seq, its effects (applied together, as one step) and
 * its size in bytes (keys plus values).
 */
public record CommitRecord(long seq, List<Effect> effects, long bytes) {
    public CommitRecord {
        if (seq <= 0) {
            throw new IllegalArgumentException("seq must be positive: " + seq);
        }
        effects = List.copyOf(effects);
        if (effects.isEmpty()) {
            throw new IllegalArgumentException("a commit record needs at least one effect");
        }
    }
}
