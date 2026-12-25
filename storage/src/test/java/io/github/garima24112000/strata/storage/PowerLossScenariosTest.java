package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import java.io.IOException;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Small runs of the log with a power failure at every call, and every state it may leave (ADR-005, section 2). After each one the
 * server starts, finds everything that was synced and nothing that was not written, and can go on.
 */
class PowerLossScenariosTest {
    private static final LogSettings ONE_FILE = new LogSettings(1L << 30, 1024);
    /** With the header, 512 bytes; and 512 bytes. So every record behind the first fills one sector. */
    private static final int FIRST_SECTOR = 512 - TestLog.HEADER - 45;
    private static final int WHOLE_SECTOR = 512 - 45;

    private final Random random = new Random();

    @Test
    void theFirstStart() throws IOException {
        PowerLossRun run = new PowerLossRun(new PowerLossDisk(), TestLog.SMALL, List.of());
        run.start();
        run.append(600, 1);
        run.sync();
        assertTrue(run.checkAllStates() > 20);
    }

    /** A disk with a log of one record that has been started twice, so blocks of the original are free. */
    private static PowerLossRun startedAgain(LogSettings settings, int size) throws IOException {
        PowerLossRun first = new PowerLossRun(new PowerLossDisk(), settings, List.of());
        first.start();
        first.append(size, 1);
        first.sync();
        PowerLossRun second = new PowerLossRun(first.disk.afterPowerLoss(), settings, List.of(first.records().getFirst()));
        second.start();
        return second;
    }

    @Test
    void aNewLogFile() throws IOException {
        PowerLossRun run = startedAgain(TestLog.SMALL, 400);
        for (int i = 0; i < 4; i++) { // two records in each file
            run.append(400, 2 + i);
            run.flush();
            if (i % 2 == 1) {
                run.sync();
            }
        }
        assertEquals(3, TestLog.logFiles(run.disk).size());
        assertTrue(run.checkAllStates() > 100);
    }

    @Test
    void theRewritingAtAStart() throws IOException {
        PowerLossRun first = new PowerLossRun(new PowerLossDisk(), ONE_FILE, List.of());
        first.start();
        first.append(300, 1);
        first.append(300, 2);
        first.sync();
        first.append(700, 3); // written, and not synced when the process dies
        first.flush();
        PowerLossRun second = first.crash();
        second.start();
        second.append(300, 4);
        second.sync();
        assertTrue(second.checkAllStates() > 200);
    }

    @Test
    void oneLargeRecord() throws IOException {
        PowerLossRun run = startedAgain(ONE_FILE, 100);
        run.append(3000, 2);
        run.sync();
        assertTrue(run.checkAllStates() > 200);
    }

    /**
     * A power failure cuts records 2 to 4. The next start frees the file they were in, and new records 2 to 4 of the same sizes
     * and times are written. Where a new one is lost, the old one of the same seq turns up at its place.
     */
    @Test
    void oldRecordsInFreedBlocksAreNeverTakenForNewOnes() throws IOException {
        PowerLossRun first = new PowerLossRun(new PowerLossDisk(), ONE_FILE, List.of());
        first.start();
        first.append(FIRST_SECTOR, 1);
        first.sync();
        for (int fill = 2; fill <= 4; fill++) {
            first.append(WHOLE_SECTOR, fill);
        }
        first.flush();
        // The blocks with records 2 to 4 had been written, but the file did not get the size to show them.
        PowerLossRun second = new PowerLossRun(first.disk.afterPowerLoss(), ONE_FILE, List.of(first.records().getFirst()));
        second.start();
        for (int fill = 12; fill <= 14; fill++) {
            second.append(WHOLE_SECTOR, fill);
        }
        second.sync();
        AtomicInteger oldRecords = new AtomicInteger();
        second.disk.forEachCut(cut -> cut.all(state -> {
            second.check(state, second.expectedAt(cut));
            for (byte[] file : state.files().values()) {
                for (int at = 512; at + 512 <= file.length; at += 512) {
                    oldRecords.addAndGet(file[at + 40] >= 2 && file[at + 40] <= 4 ? 1 : 0);
                }
            }
        }));
        assertTrue(oldRecords.get() > 10, "old records seen: " + oldRecords);
    }

    /** Garbage among unsynced bytes is the end of an interrupted write. Garbage over synced ones is cut or refused by ADR-004's rule. */
    @Test
    void tornSectors() throws IOException {
        int torn = 0;
        int harmed = 0;
        for (int round = 0; round < 40; round++) {
            PowerLossRun run = startedAgain(round % 2 == 0 ? ONE_FILE : TestLog.SMALL, 50);
            for (int i = 0; i < 6; i++) {
                run.append(5 + random.nextInt(300), 2 + i);
                run.flush();
                if (random.nextInt(3) == 0) {
                    run.sync();
                }
            }
            for (int calls = 0; calls <= run.disk.calls(); calls++) {
                PowerCut cut = run.disk.cutAt(calls);
                for (DiskState state : cut.usual(random)) {
                    run.check(state, run.expectedAt(cut));
                    torn += state.what().contains("torn") ? 1 : 0;
                }
                DiskState state = cut.harmedSector(random).orElse(null);
                if (state != null) {
                    run.checkHarmed(state, cut.everythingKept());
                    harmed++;
                }
            }
        }
        assertTrue(torn > 100 && harmed > 100, torn + " torn, " + harmed + " harmed");
    }
}
