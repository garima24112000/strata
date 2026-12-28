package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.server.CrashHarnessTest.Tally;
import java.util.Locale;
import java.util.Random;

/**
 * Many cycles of {@link CrashHarnessTest}, for {@code scripts/crash.sh}. A directory takes a limited number of them, because its tables
 * are never merged and every start reads all of them; then the next one starts empty. Stops at the first failure.
 * Arguments: the level, the cycles, the cycles for each directory.
 */
final class CrashCycles {
    private CrashCycles() {
    }

    public static void main(String[] args) throws Exception {
        Persistence.Durability level = Persistence.Durability.valueOf(args[0].toUpperCase(Locale.ROOT));
        int cycles = Integer.parseInt(args[1]);
        int each = Integer.parseInt(args[2]);
        Tally all = Tally.NONE;
        while (all.kills() < cycles) {
            long seed = new Random().nextLong();
            Tally tally = CrashHarnessTest.cycles(level, Math.min(each, cycles - all.kills()), seed);
            all = all.plus(tally);
            System.out.println("crash: " + args[0] + ", seed " + seed + ": " + tally + " (" + all.kills() + " of " + cycles + ")");
        }
        System.out.println("crash: PASS " + args[0] + ": " + all);
    }
}
