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
        System.out.println("power-loss: PASS " + args[0] + ": " + all);
        System.exit(0);
    }

    private static Tally run(Persistence.Durability level, ServerConfig.Layer layer, int kind, long seed, Path kept) throws Exception {
        if (kind == SETTINGS.length) {
            return PowerLossRestartTest.restarts(PowerLossRestartTest.setting(level, layer, new Random(seed).nextInt(2)), seed, kept);
        }
        if (kind > SETTINGS.length) {
            return PowerLossRestartTest.failedSync(PowerLossRestartTest.setting(level, layer, new Random(seed).nextInt(2)), seed, kept).tally();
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
