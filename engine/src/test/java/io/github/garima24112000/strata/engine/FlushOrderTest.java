package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TableFiles;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Flushes that finish in any order are installed in the order of their seqs, and none begins too early (ADR-011, sections 2 and 5). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FlushOrderTest {
    private static final int FLUSHES = 4;

    private static void forEachOrder(List<Integer> chosen, List<Integer> left, Consumer<List<Integer>> each) {
        if (left.isEmpty()) {
            each.accept(chosen);
        }
        for (Integer next : left) {
            List<Integer> with = new ArrayList<>(chosen);
            with.add(next);
            List<Integer> without = new ArrayList<>(left);
            without.remove(next);
            forEachOrder(with, without, each);
        }
    }

    private static void awaitHeld(LogOnTestDisk log, int calls) throws InterruptedException {
        while (log.gate.heldCalls() < calls) {
            Thread.sleep(1);
        }
    }

    /** Planted M1. Four flushes are held at the sync of their tables, and let go in each of the 24 orders. */
    @Test
    void kNeverPassesAnUnflushedRange() {
        List<List<Integer>> orders = new ArrayList<>();
        forEachOrder(List.of(), List.of(1, 2, 3, 4), orders::add);
        assertEquals(24, orders.size());
        for (List<Integer> order : orders) {
            try {
                finishIn(order);
            } catch (Exception e) {
                throw new AssertionError("order " + order, e);
            }
        }
    }

    private static void finishIn(List<Integer> order) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(1, Long.MAX_VALUE, FLUSHES, FLUSHES));
        for (int table = 1; table <= FLUSHES; table++) {
            log.gate.hold(Kind.FORCE, TableFiles.name(table));
        }
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1"), Cmd.rpush("l", "x"), Cmd.rpush("l", "y"), Cmd.set("a", "4"));
            awaitHeld(log, FLUSHES);
            Map<String, String> all = null;
            List<Integer> finished = new ArrayList<>();
            for (int table : order) {
                log.gate.release(Kind.FORCE, TableFiles.name(table));
                finished.add(table);
                log.flusher().await(f -> f.isStopped() || f.written() == finished.size() && !f.isInstalling());
                long unbroken = 0;
                while (finished.contains((int) unbroken + 1)) {
                    unbroken++;
                }
                String after = "order " + order + ", after " + finished + ": ";
                assertEquals(unbroken, FlushKit.checkpoint(log), after + "K; " + log.warnings);
                assertEquals(java.util.stream.LongStream.rangeClosed(1, unbroken).boxed().toList(), FlushKit.listed(log), after + "the list");
                for (boolean power : List.of(false, true)) {
                    LogOnTestDisk found = log.restart(power);
                    assertEquals(unbroken, found.log.checkpoint(), after + "what a start finds");
                    Map<String, String> content = FlushKit.content(found);
                    all = all == null ? content : all;
                    assertEquals(all, content, after + "the state after a crash");
                    assertEquals(4, found.log.state().lastSeq());
                }
            }
            assertEquals(Map.of("a", "at " + Expiry.NONE + ": 4", "l", "at " + Expiry.NONE + ": " + new ListHeader(2, 0, 2, Expiry.NONE) + " x y"), all);
            assertEquals(List.of(), h.fatals);
        }
    }

    /** Two tables become ready while another thread replaces the manifest: that thread installs them too, in one more manifest. */
    @Test
    void whoeverInstallsLooksAgain() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(1, Long.MAX_VALUE, 3, 3));
        log.gate.hold(Kind.RENAME, "MANIFEST");
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1"));
            awaitHeld(log, 1);
            FlushKit.run(h, Cmd.set("a", "2"), Cmd.set("a", "3"));
            log.flusher().await(f -> f.written() == 3);
            assertEquals(0, FlushKit.checkpoint(log));
            log.gate.release();
            FlushKit.awaitInstalled(log);
            assertEquals(List.of(1L, 2L, 3L), FlushKit.listed(log));
            assertEquals(2, FlushKit.manifest(log).edition(), "the second manifest has both");
        }
    }

    /** Planted M9. At {@code everysec} a table waits for the sync of the log, and a freeze asks for it: the log's clock stands still. */
    @Test
    void noTableIsBegunBeforeItsWritesAreSynced() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC, FlushKit.EACH);
        log.gate.hold(Kind.FORCE, "wal-");
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.set("a", "1"), Cmd.set("b", "2"));
            log.flusher().await(Flusher::isIdle);
            assertEquals(List.of(), log.gate.between(() -> log.disk.list().stream().filter(name -> name.startsWith("table-")).toList()),
                    "acknowledged and not synced, so in no table");
            assertEquals(0, log.info().durableSeq());
            assertEquals(2, log.flusher().waiting());
            log.gate.release();
            FlushKit.awaitInstalled(log);
            assertEquals(2, FlushKit.checkpoint(log));
            assertTrue(log.info().durableSeq() >= 2);
        }
    }
}
