package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.server.PowerLossRun.Events;
import io.github.garima24112000.strata.server.PowerLossRun.Setting;
import io.github.garima24112000.strata.server.PowerLossRun.Tally;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Many runs of {@link PowerLossTest} and {@link PowerLossRestartTest}, for {@code scripts/power-loss.sh}. They take turns: the settings of
 * the first, then the two kinds of the second, on both connection layers. Stops at the first failure.
 * Arguments: the level, the number of runs, the directory where a failure is kept.
 */
final class PowerLossRuns {
    /** The settings in the order they are used: the ones that leave much unsynced first. */
    private static final int[] SETTINGS = {1, 2, 0, 3};
    private static final int KINDS = SETTINGS.length + 2;

    /** At everysec there is one more run with the real B for so many others; every second one of these writes tables. */
    private static final int REAL_B_EVERY = 20;

    private PowerLossRuns() {
    }

    public static void main(String[] args) throws Exception {
        Persistence.Durability level = Persistence.Durability.valueOf(args[0].toUpperCase(Locale.ROOT));
        int runs = Integer.parseInt(args[1]);
        Path kept = Path.of(args[2]);
        Tally all = Tally.NONE;
        for (int i = 0; i < runs; i++) {
            long seed = new Random().nextLong();
            ServerConfig.Layer layer = (i / KINDS + i) % 2 == 0 ? ServerConfig.Layer.THREADS : ServerConfig.Layer.EVENT_LOOP;
            int kind = i % KINDS;
            String name = args[0] + " " + (i + 1) + " of " + runs + ", " + layer + ", "
                    + (kind < SETTINGS.length ? "load " + SETTINGS[kind] : kind == SETTINGS.length ? "restarts" : "failed sync") + ", seed " + seed;
            Tally tally;
            try {
                tally = run(level, layer, kind, seed, kept);
            } catch (AssertionError e) {
                System.out.println("power-loss: FAIL " + name + ": " + e.getMessage());
                System.exit(1);
                return;
            }
            all = all.plus(tally);
            System.out.println("power-loss: " + name + ": " + tally);
        }
        if (level == Persistence.Durability.EVERYSEC) {
            Tally real = Tally.NONE;
            for (int i = 0; i < Math.max(2, runs / REAL_B_EVERY); i++) {
                long seed = new Random().nextLong();
                PowerLossRun run = PowerLossTest.realB(ServerConfig.Layer.values()[i / 2 % 2], i % 2 == 0 ? 0 : 4 << 20, seed, kept);
                if (!run.problems().isEmpty()) {
                    System.out.println("power-loss: FAIL the real B, seed " + seed + ": " + run.problems());
                    System.exit(1);
                }
                real = real.plus(run.tally());
            }
            System.out.println("power-loss: the real B of 32 MiB: " + real);
        }
        System.out.println("power-loss: PASS " + args[0] + ": " + all);
        System.exit(0);
    }

    private static Tally run(Persistence.Durability level, ServerConfig.Layer layer, int kind, long seed, Path kept) throws Exception {
        if (kind == SETTINGS.length && new Random(seed).nextBoolean()) {
            return PowerLossRestartTest.killedAfterARename(PowerLossRestartTest.setting(level, layer, 0), seed, kept);
        }
        if (kind == SETTINGS.length) {
            return PowerLossRestartTest.restarts(PowerLossRestartTest.setting(level, layer, new Random(seed).nextInt(4)), seed, kept);
        }
        if (kind > SETTINGS.length && new Random(seed).nextBoolean()) {
            return PowerLossRestartTest.failedSyncAfterARename(level, layer, seed, kept).tally();
        }
        if (kind > SETTINGS.length) {
            return PowerLossRestartTest.failedSync(PowerLossRestartTest.setting(level, layer, new Random(seed).nextInt(4)), seed, kept).tally();
        }
        Setting setting = PowerLossTest.settings(level, layer).get(SETTINGS[kind]);
        PowerLossRun run = new PowerLossRun("load", setting, seed, kept);
        run.load(PowerLossRun.mixed(setting.padding()), PowerLossTest.COMMANDS, Events.NONE);
        run.failEverywhere();
        List<String> wrong = run.problems().values().stream().flatMap(List::stream).toList();
        if (!wrong.isEmpty()) {
            throw new AssertionError(String.join("\n  ", wrong));
        }
        run.checkWhole();
        return run.tally();
    }
}
