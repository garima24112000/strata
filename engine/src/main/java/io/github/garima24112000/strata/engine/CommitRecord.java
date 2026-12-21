package io.github.garima24112000.strata.engine;

import java.util.List;

/**
 * One write handed to the commit stage: its seq, its command's executor time (ADR-009, invariant
 * E-4: never decreasing along the log), its effects (applied together, as one step) and its size in
 * bytes (the effects' staged bytes).
 */
public record CommitRecord(long seq, long time, List<Effect> effects, long bytes) {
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
