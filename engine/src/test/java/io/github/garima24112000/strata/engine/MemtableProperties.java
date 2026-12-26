package io.github.garima24112000.strata.engine;

import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.statistics.Statistics;

/**
 * ADR-011, sections 1, 2 and 10: whatever is written, expires, fails and is frozen when, the memtables merged as a start would load the
 * tables written from them are the committed in-memory map. Checked after every step.
 */
class MemtableProperties {
    private static final String[] KEYS = {"a", "b", "c"};

    private record Seen(boolean failure, boolean manyMemtables, boolean removedField, boolean expiredOnly) {
    }

    @Property
    void theMemtablesMergedAreTheCommittedMap(@ForAll long seed) {
        Seen seen = TryTimeLimit.run(() -> run(new Random(seed)));
        cover("a failure", seen.failure(), 5);
        cover("three memtables or more", seen.manyMemtables(), 30);
        cover("a removed field above an older memtable", seen.removedField(), 5);
        cover("an expired key that only the memtables have", seen.expiredOnly(), 5);
    }

    private static void cover(String what, boolean seen, double atLeast) {
        Statistics.label(what).collect(seen);
        Statistics.label(what).coverage(c -> c.check(true).percentage(p -> p >= atLeast));
    }

    private static Seen run(Random random) {
        // Small limits freeze by themselves; the largest never do, so that only the explicit freezes count.
        MemtableLimits limits = switch (random.nextInt(3)) {
            case 0 -> new MemtableLimits(1 + random.nextInt(2_000), Long.MAX_VALUE);
            case 1 -> new MemtableLimits(Long.MAX_VALUE, 1 + random.nextInt(1_000));
            default -> MemtableKit.NEVER_FULL;
        };
        boolean failed = false;
        boolean removedField = false;
        boolean expiredOnly = false;
        try (Harness h = MemtableKit.harness(limits)) {
            Client c = h.client();
            int steps = 10 + random.nextInt(60);
            for (int i = 0; i < steps; i++) {
                switch (random.nextInt(20)) {
                    case 0, 1, 2 -> h.stage.releaseThrough(Math.min(h.lastAssigned(), h.commitPoint() + 1 + random.nextInt(4)));
                    case 3 -> {
                        if (!failed) {
                            h.stage.releaseAll();
                        }
                    }
                    case 4, 5 -> MemtableKit.freeze(h);
                    case 6 -> h.slices(1);
                    case 7 -> {
                        if (!failed && random.nextInt(8) == 0) {
                            h.stage.failNow();
                            failed = true;
                        }
                    }
                    default -> c.send(command(random, i));
                }
                h.clock.advance(random.nextInt(3));
                h.sync();
                MemtableKit.check(h);
                removedField |= MemtableKit.is(h, m -> !m.frozen().isEmpty() && m.active().entries().values().stream()
                        .anyMatch(e -> e instanceof Memtable.HashEntry x && x.fields().values().stream().anyMatch(f -> f.value() == null)));
                expiredOnly |= MemtableKit.number(h, m -> MemtableKit.merge(MemtableKit.newestFirst(m)).size()) > h.committedSize();
            }
            boolean many = MemtableKit.number(h, m -> m.frozen().size()) >= 2;
            if (!failed) {
                h.stage.releaseAll();
                h.sync();
                MemtableKit.check(h);
            }
            return new Seen(failed, many, removedField, expiredOnly);
        }
    }

    private static Command command(Random random, int i) {
        int kind = random.nextInt(21);
        // Mostly each type has its own key, so that lists and hashes live long enough; sometimes the types meet.
        String key = KEYS[random.nextInt(4) == 0 ? random.nextInt(KEYS.length) : kind < 9 ? 0 : kind < 15 ? 1 : 2];
        String value = Integer.toString(i);
        String field = "f" + random.nextInt(3);
        return switch (kind) {
            case 0, 1 -> Cmd.set(key, value);
            case 2 -> Cmd.setPx(key, value, 1 + random.nextInt(20));
            case 3 -> Cmd.del(key, KEYS[random.nextInt(KEYS.length)]);
            case 4, 5 -> Cmd.pexpire(KEYS[random.nextInt(KEYS.length)], random.nextInt(25));
            case 6 -> Cmd.persist(KEYS[random.nextInt(KEYS.length)]);
            case 7 -> Cmd.incr(key);
            case 8 -> Cmd.mset(key, value, KEYS[random.nextInt(KEYS.length)], value + "m");
            case 9, 10 -> Cmd.rpush(key, value, value + "r");
            case 11, 12 -> Cmd.lpush(key, value, value + "l");
            case 13 -> random.nextBoolean() ? Cmd.lpop(key) : Cmd.rpop(key);
            case 14 -> random.nextBoolean() ? Cmd.lpop(key, 3) : Cmd.rpop(key, 3);
            case 15, 16, 17 -> Cmd.hset(key, field, value, random.nextBoolean() ? "g" : "h", value);
            default -> Cmd.hdel(key, field, "g");
        };
    }
}
