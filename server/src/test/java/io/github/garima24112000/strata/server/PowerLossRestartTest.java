package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.PowerLossMachine;
import io.github.garima24112000.strata.server.PowerLossRun.Events;
import io.github.garima24112000.strata.server.PowerLossRun.Setting;
import io.github.garima24112000.strata.server.PowerLossRun.Tally;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Several starts of the server on one machine, with process crashes, power failures and failed syncs between them (ADR-005, rules R6
 * and R7). Every start reads all keys first. At the end the power fails at every place since the last power failure.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PowerLossRestartTest {
    private static final int COMMANDS = 160;

    /** @param run every fourth one has the production server's memtables and writes no tables; the others write many */
    static Setting setting(Persistence.Durability level, ServerConfig.Layer layer, int run) {
        return new Setting(level, layer, PowerLossTest.SMALL_B, 5_000, 1_000, 100_000, run % 4 == 3 ? 0 : 5_000);
    }

    /** Load, process crash, load, power failure, load, process crash, load; then the power fails everywhere. Planted H7 and H8. */
    @Test
    void whatFollowsARestartIsSafe() throws Exception {
        for (Persistence.Durability level : PowerLossTest.LEVELS) {
            Tally tally = Tally.NONE;
            for (int i = 0; i < 3; i++) {
                tally = tally.plus(restarts(setting(level, TestServer.taskLayer(), i), new Random().nextLong(), PowerLossTest.KEPT));
            }
            System.out.println("power loss: restarts, " + level + ", " + TestServer.taskLayer() + ": " + tally);
        }
    }

    /** One run of it. */
    static Tally restarts(Setting setting, long seed, Path kept) throws Exception {
        Random random = new Random(seed);
        PowerLossRun run = new PowerLossRun("restarts", setting, seed, kept);
        for (int round = 0; round < 2; round++) {
            PowerLossMachine.Crashed crashed = run.load(PowerLossRun.mixed(setting.padding()), COMMANDS,
                    new Events(0, 1 + random.nextInt(COMMANDS)));
            run.restart(crashed);
            run.load(PowerLossRun.mixed(setting.padding()), COMMANDS, Events.NONE);
            if (round == 0) {
                run.losePower();
            }
        }
        run.failEverywhere(false);
        assertEquals(Map.of(), run.problems());
        run.checkWhole();
        return run.tally();
    }

    /**
     * The start trusts a manifest whose name is not synced, and deletes the log files that it makes superfluous. Then the power fails,
     * everywhere from that start on.
     */
    @Test
    void aKillAfterARenameThenAPowerFailure() throws Exception {
        for (Persistence.Durability level : PowerLossTest.LEVELS) {
            Tally tally = Tally.NONE;
            for (int i = 0; i < 3; i++) {
                tally = tally.plus(killedAfterARename(setting(level, TestServer.taskLayer(), 0), new Random().nextLong(), PowerLossTest.KEPT));
            }
            System.out.println("power loss: a kill after a rename, " + level + ", " + TestServer.taskLayer() + ": " + tally);
        }
    }

    /**
     * One run of it. The setting must have small memtables. The first load writes enough for more than three of them: the third waits until
     * the first is a table (ADR-011, the gate), so a manifest is replaced however slow the thread that flushes is.
     */
    static Tally killedAfterARename(Setting setting, long seed, Path kept) throws Exception {
        PowerLossRun run = new PowerLossRun("after-a-rename", setting, seed, kept);
        run.load(PowerLossRun.mixed(setting.padding()), 4 * COMMANDS, Events.NONE);
        run.restartAfterARename();
        run.load(PowerLossRun.mixed(setting.padding()), COMMANDS / 2, Events.NONE);
        run.failEverywhere();
        assertEquals(Map.of(), run.problems());
        run.checkWhole();
        return run.tally();
    }

    /**
     * The same, and the sync behind the rename has failed: no later sync of the directory makes that name safe, only a new manifest does
     * (ADR-011, section 6, row 6-7). Planted M10R.
     */
    @Test
    void aFailedSyncAfterARenameThenAPowerFailure() throws Exception {
        for (Persistence.Durability level : PowerLossTest.LEVELS) {
            Tally tally = Tally.NONE;
            long failures = 0;
            for (int i = 0; i < 3; i++) {
                PowerLossRun run = failedSyncAfterARename(level, TestServer.taskLayer(), new Random().nextLong(), PowerLossTest.KEPT);
                failures += run.failures();
                tally = tally.plus(run.tally());
            }
            System.out.println("power loss: a failed sync after a rename, " + level + ", " + TestServer.taskLayer() + ": " + failures + " failures, " + tally);
            assertEquals(3, failures, "every start ended after the failed sync");
        }
    }

    /**
     * One run of it, with small log files, so that the start has some to delete. The sync fails on the thread that flushes, at a time of
     * its own, so the clients go on until one of them hears of it; the many commands are only the end of a run in which none does.
     */
    static PowerLossRun failedSyncAfterARename(Persistence.Durability level, ServerConfig.Layer layer, long seed, Path kept) throws Exception {
        Setting setting = new Setting(level, layer, PowerLossTest.SMALL_B, 1_500, 1_000, 100_000, 5_000);
        PowerLossRun run = new PowerLossRun("failed-sync-after-a-rename", setting, seed, kept);
        run.failSyncAfterTheNextManifest();
        PowerLossMachine.Crashed crashed = run.load(PowerLossRun.mixed(setting.padding()), 20 * COMMANDS,
                Events.crashAfterFailure(10));
        assertNotNull(crashed, "a client heard of the failed sync");
        run.restart(crashed);
        run.load(PowerLossRun.mixed(setting.padding()), COMMANDS / 2, Events.NONE);
        run.failEverywhere();
        assertEquals(Map.of(), run.problems());
        run.checkWhole();
        return run;
    }

    /**
     * After a failed sync the system may count data as written that is not on the disk. The process dies, the next one reads that data and
     * tells clients about it; then the power fails. Planted H14.
     */
    @Test
    void aFailedSyncThenARestartThenAPowerFailure() throws Exception {
        for (Persistence.Durability level : PowerLossTest.LEVELS) {
            Tally tally = Tally.NONE;
            long failures = 0;
            for (int i = 0; i < 4; i++) {
                PowerLossRun run = failedSync(setting(level, TestServer.taskLayer(), i), new Random().nextLong(), PowerLossTest.KEPT);
                failures += run.failures();
                tally = tally.plus(run.tally());
            }
            System.out.println("power loss: failed syncs, " + level + ", " + TestServer.taskLayer() + ": " + failures + " failures, " + tally);
            assertTrue(failures >= 2, "most starts ended after a failed sync: " + failures + " of 4");
        }
    }

    /** One run of it. */
    static PowerLossRun failedSync(Setting setting, long seed, Path kept) throws Exception {
        Random random = new Random(seed);
        PowerLossRun run = new PowerLossRun("failed-sync", setting, seed, kept);
        PowerLossMachine.Crashed crashed = run.load(PowerLossRun.mixed(setting.padding()), COMMANDS,
                new Events(1 + random.nextInt(COMMANDS / 4), COMMANDS - random.nextInt(COMMANDS / 4)));
        run.restart(crashed);
        run.load(PowerLossRun.mixed(setting.padding()), COMMANDS / 2, Events.NONE);
        run.failEverywhere(false);
        assertEquals(Map.of(), run.problems());
        run.checkWhole();
        return run;
    }
}
