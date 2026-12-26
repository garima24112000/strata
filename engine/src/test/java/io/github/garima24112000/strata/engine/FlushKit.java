package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.ListedTable;
import io.github.garima24112000.strata.storage.TableFiles;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Servers that write tables on a test disk. */
final class FlushKit {
    /** Every record has a memtable, and so a table, of its own. */
    static final MemtableLimits EACH = new MemtableLimits(1, Long.MAX_VALUE, 2, Integer.MAX_VALUE);
    /** The same, and at most two wait, as in the server. A full one behind them takes more writes until one is installed. */
    static final MemtableLimits EACH_WITH_GATE = new MemtableLimits(1, Long.MAX_VALUE);

    private FlushKit() {
    }

    static Harness start(LogOnTestDisk log, long clock) {
        return new Harness(log.log.stage(), Harness.settings(ManualClock.frozenAt(clock)), log.log.state());
    }

    /** Sends the commands one after the other, each after the reply to the one before it. */
    static void run(Harness h, Command... commands) throws InterruptedException {
        Client c = h.client();
        for (int i = 0; i < commands.length; i++) {
            c.send(commands[i]);
            c.awaitReplies(i + 1, Harness.LIMIT);
        }
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + Harness.LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timed out waiting for: " + what);
            Thread.sleep(1);
        }
    }

    /** The state after each of the writes, each of which gets a seq, on a server without a disk. */
    static List<Map<String, String>> statesAfter(Command... writes) throws InterruptedException {
        List<Map<String, String>> states = new ArrayList<>(List.of(Map.of()));
        StartState state = StartState.empty();
        try (Harness h = new Harness(new ImmediateCommitStage(), Harness.settings(ManualClock.frozenAt(Harness.START)), state)) {
            for (Command write : writes) {
                run(h, write);
                h.sync();
                states.add(LogKit.content(state.store()));
            }
        }
        return states;
    }

    /** Waits until every frozen memtable is in a table that is listed, and the log files that are no longer needed are deleted. */
    static void awaitInstalled(LogOnTestDisk log) throws InterruptedException {
        log.flusher().await(f -> f.waiting() == 0 && !f.isInstalling() || f.isStopped());
        assertEquals(0, log.flusher().waiting(), () -> "a flush failed: " + log.warnings);
    }

    /** The manifest as the running system shows it, or null. */
    static TableFiles.Listed manifest(LogOnTestDisk log) {
        return log.gate.between(() -> {
            try {
                return TableFiles.manifest(log.disk);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
    }

    static long checkpoint(LogOnTestDisk log) {
        TableFiles.Listed manifest = manifest(log);
        return manifest == null ? 0 : manifest.checkpoint();
    }

    /** The last seqs of the listed tables. */
    static List<Long> listed(LogOnTestDisk log) {
        TableFiles.Listed manifest = manifest(log);
        return manifest == null ? List.of() : manifest.tables().stream().map(ListedTable::maxSeq).toList();
    }

    static Map<String, String> content(LogOnTestDisk log) {
        return LogKit.content(log.log.state().store());
    }
}
