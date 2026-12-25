package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** One {@code MSET} over several sectors, a power failure at every call, and every state it may leave (ADR-005, section 2). */
class PowerLossMsetTest {
    @Test
    void anMsetIsThereCompletelyOrNotAtAll() throws IOException {
        String large = "v".repeat(900);
        List<CommitRecord> records = LogKit.records(Cmd.mset("a", "old", "x", "1"), Cmd.mset("a", large, "b", large, "c", large));
        Map<String, String> before = LogKit.content(LogKit.apply(records.subList(0, 1)));
        Map<String, String> after = LogKit.content(LogKit.apply(records));

        PowerLossDisk disk = LogKit.disk(records.subList(0, 1)).afterPowerLoss();
        LogOnTestDisk log = new LogOnTestDisk(disk, LogKit.ONE_FILE, LogOnTestDisk.NO_LIMIT, UnaryOperator.identity());
        LogKit.append(log, records.subList(1, 2));

        int[] found = new int[2];
        int[] last = new int[2];
        disk.forEachCut(cut -> {
            last[0] = 0;
            last[1] = 0;
            check(cut, before, after, last);
            found[0] += last[0];
            found[1] += last[1];
        });
        assertTrue(found[0] > 50 && found[1] > 0, found[0] + " states without it, " + found[1] + " with it");
        assertEquals(0, last[0], "it was committed, so in the end it is always there");
    }

    private static void check(PowerCut cut, Map<String, String> before, Map<String, String> after, int[] found) {
        cut.all(state -> {
            try {
                Map<String, String> content = LogKit.content(LogKit.recover(state.disk()).state().store());
                assertTrue(content.equals(before) || content.equals(after), () -> state + " gave " + content.keySet());
                found[content.equals(after) ? 1 : 0]++;
            } catch (IOException e) {
                throw new AssertionError("a start refused: " + state, e);
            }
        });
    }
}
