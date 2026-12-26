package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.PowerLossMachine;
import io.github.garima24112000.strata.server.HistoryChecker.Broken;
import io.github.garima24112000.strata.server.PowerLossRun.Events;
import io.github.garima24112000.strata.server.PowerLossRun.Setting;
import io.github.garima24112000.strata.server.PowerLossRun.Tally;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The server under load, a power failure at every call to its simulated disk, and every state that can leave, or many of them (ADR-005).
 * Each test asks for one promise; the runs are the same for all of them, 4 settings at each level, and are made once.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PowerLossTest {
    static final Path KEPT = Path.of("build", "reports", "power-loss");
    static final int COMMANDS = 600;
    /** Small, so that a run of this size reaches it. {@link #everysecLosesAtMostB} has a run with the real one too. */
    static final long SMALL_B = 20_000;

    /** The first one writes little at a time, the others leave more than one sector loose. Two of the four write tables. */
    static List<Setting> settings(Persistence.Durability level, ServerConfig.Layer layer) {
        return List.of(new Setting(level, layer, SMALL_B, 500, 0, 100_000, 3_000),
                new Setting(level, layer, SMALL_B, 500, 2_000, 100_000, 0),
                new Setting(level, layer, SMALL_B, 20_000, 2_000, 1_000_000, 15_000),
                new Setting(level, layer, SMALL_B, 1L << 30, 2_000, 1_000_000, 0));
    }

    static final List<Persistence.Durability> LEVELS = List.of(Persistence.Durability.ALWAYS, Persistence.Durability.EVERYSEC);

    private record Result(Map<Broken, List<String>> problems, Tally tally) {
    }

    private static final Map<Persistence.Durability, Result> RESULTS = new EnumMap<>(Persistence.Durability.class);

    private static synchronized Result result(Persistence.Durability level) throws Exception {
        Result done = RESULTS.get(level);
        if (done != null) {
            return done;
        }
        long began = System.nanoTime();
        Map<Broken, List<String>> problems = new EnumMap<>(Broken.class);
        Tally tally = Tally.NONE;
        for (Setting setting : settings(level, TestServer.taskLayer())) {
            PowerLossRun run = new PowerLossRun("load", setting, new Random().nextLong(), KEPT);
            run.load(PowerLossRun.mixed(setting.padding()), COMMANDS, Events.NONE);
            run.failEverywhere();
            run.checkWhole();
            run.problems().forEach((broken, texts) -> problems.computeIfAbsent(broken, b -> new ArrayList<>()).addAll(texts));
            tally = tally.plus(run.tally());
        }
        System.out.println("power loss: " + level + ", " + TestServer.taskLayer() + ": " + tally + ", "
                + (System.nanoTime() - began) / 1_000_000 + " ms");
        assertTrue(!problems.isEmpty() // then a run ends early, and the tests say what is wrong
                || tally.loaded() > 150 && tally.mostPieces() >= 8 && tally.harmed() > 20 && tally.fromTables() > 500, "the load left enough unsynced: " + tally);
        Result result = new Result(problems, tally);
        RESULTS.put(level, result);
        return result;
    }

    private static void assertKept(Persistence.Durability level, Broken promise) throws Exception {
        assertEquals(List.of(), result(level).problems().getOrDefault(promise, List.of()));
    }

    /** Planted H1, H4, H5 and H6. */
    @Test
    void nothingAcknowledgedIsLostUnderAlways() throws Exception {
        assertKept(Persistence.Durability.ALWAYS, Broken.ACKNOWLEDGED_WRITE);
    }

    /** Planted H15. */
    @Test
    void nothingAnyoneSawIsLostUnderAlways() throws Exception {
        assertKept(Persistence.Durability.ALWAYS, Broken.SEEN_WRITE);
    }

    /** Planted H2, H10, H11 and H16. */
    @Test
    void theRecoveredStateIsAPrefix() throws Exception {
        assertKept(Persistence.Durability.ALWAYS, Broken.PREFIX);
        assertKept(Persistence.Durability.EVERYSEC, Broken.PREFIX);
    }

    /** Planted H9. The runs with the small B reach it; the run with the real one is {@link #everysecLosesAtMostTheRealB}. */
    @Test
    void everysecLosesAtMostB() throws Exception {
        assertKept(Persistence.Durability.EVERYSEC, Broken.LIMIT);
        long lost = result(Persistence.Durability.EVERYSEC).tally().mostLost();
        assertTrue(lost > SMALL_B / 2, "the runs come near B: at most " + lost + " bytes lost");
    }

    /** B as in production, 32 MiB, and values of 500,000 bytes on a disk with slow syncs. (Values of 1 MiB would take twice their size of the heap.) */
    @Test
    @Tag("layer-independent") // B belongs to the log; the runs with the small one use both layers
    void everysecLosesAtMostTheRealB() throws Exception {
        PowerLossMachine.Settings production = PowerLossMachine.Settings.production(LogLevel.EVERYSEC);
        assertEquals(32L << 20, production.maxUnsyncedBytes());
        Setting setting = new Setting(Persistence.Durability.EVERYSEC, TestServer.taskLayer(), production.maxUnsyncedBytes(),
                production.segmentBytes(), 0, 300_000_000, 0);
        PowerLossRun run = new PowerLossRun("real-b", setting, new Random().nextLong(), KEPT);
        run.load(PowerLossRun.large(500_000), 72, Events.NONE);
        run.loseEverythingUnsynced(5);
        System.out.println("power loss: the real B, " + TestServer.taskLayer() + ": " + run.tally());
        assertEquals(Map.of(), run.problems());
        assertTrue(run.tally().mostLost() > production.maxUnsyncedBytes() / 2, "the run comes near B: " + run.tally());
    }

    /** Planted H3. */
    @Test
    void anMsetIsThereCompletelyOrNotAtAll() throws Exception {
        for (Persistence.Durability level : LEVELS) {
            Setting setting = new Setting(level, TestServer.taskLayer(), SMALL_B, 20_000, 700, 500_000, 5_000);
            PowerLossRun run = new PowerLossRun("mset", setting, new Random().nextLong(), KEPT);
            run.load(PowerLossRun.msets(setting.padding()), 200, Events.NONE);
            run.failEverywhere();
            System.out.println("power loss: MSET, " + level + ", " + TestServer.taskLayer() + ": " + run.tally());
            assertEquals(Map.of(), run.problems());
            assertTrue(run.tally().loaded() > 20, "the load left enough unsynced: " + run.tally());
            run.checkWhole();
        }
    }

    /**
     * Planted H12 and H13. A record says up to where the log was synced when it was written; if that is too much, a loss that is allowed
     * looks like damage. The random loads meet this only when a write comes during a sync by luck, so one run makes sure of it.
     */
    @Test
    void aStartNeverRefusesAfterAPowerFailure() throws Exception {
        Setting setting = new Setting(Persistence.Durability.EVERYSEC, TestServer.taskLayer(), SMALL_B, 1L << 30, 0, 0, 0);
        PowerLossRun run = new PowerLossRun("write-during-sync", setting, new Random().nextLong(), KEPT);
        run.writeDuringASync();
        run.failEverywhere();
        System.out.println("power loss: a write during a sync, " + TestServer.taskLayer() + ": " + run.tally());
        assertEquals(Map.of(), run.problems());
        run.checkWhole();
        assertKept(Persistence.Durability.ALWAYS, Broken.START);
        assertKept(Persistence.Durability.EVERYSEC, Broken.START);
    }
}
