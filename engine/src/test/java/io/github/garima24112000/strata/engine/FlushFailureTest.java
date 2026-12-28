package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.FailingDisk;
import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TableFiles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Failures of the log and of a flush (ADR-011, sections 2 and 9). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FlushFailureTest {
    /** Planted M8. The writes are executed, and the sync that would commit them fails. */
    @Test
    void noTableHoldsAWriteFromFOn() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH);
            long f;
            try (Harness h = FlushKit.start(log, Harness.START)) {
                FlushKit.run(h, Cmd.set("a", "1"));
                FlushKit.awaitInstalled(log);
                log.gate.hold(Kind.FORCE, "wal-");
                Client c = h.client();
                c.send(Cmd.set("a", "2"), Cmd.set("b", "3"), Cmd.set("c", "4"));
                h.sync();
                if (level == LogLevel.EVERYSEC) {
                    c.awaitReplies(3, Harness.LIMIT); // acknowledged; only their sync is missing
                }
                log.flusher().await(Flusher::isIdle);
                log.gate.failNext(Kind.FORCE, "wal-");
                log.gate.release();
                FlushKit.await("the failure", () -> h.failurePoint() != 0);
                f = h.failurePoint();
                assertEquals(level == LogLevel.ALWAYS ? 2 : 5, f);
            }
            long durable = 1;
            for (String table : TableFiles.tables(log.disk)) {
                assertTrue(TableFiles.maxSeq(log.disk, table) <= durable, () -> level + ": " + table + " holds a write that was never synced, F is " + f);
            }
            assertEquals(1, FlushKit.checkpoint(log));
            assertEquals(Map.of("a", "at " + Expiry.NONE + ": 1"), FlushKit.content(log.restart(true)));
        }
    }

    /** Planted M23. The first failed call of a flush ends the writes, as one of the log does; nothing acknowledged is lost. */
    @Test
    void aFailedFlushMakesTheNodeReadOnly() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH);
            log.gate.failNext(Kind.WRITE, "table-");
            try (Harness h = FlushKit.start(log, Harness.START)) {
                FlushKit.run(h, Cmd.set("a", "1"));
                FlushKit.await("the failure", () -> h.failurePoint() != 0);
                assertEquals(2, h.failurePoint(), "C + 1");
                Client c = h.client();
                c.send(Cmd.set("b", "2"), Cmd.get("a"));
                List<Reply> replies = c.awaitReplies(2, Harness.LIMIT);
                assertTrue(assertInstanceOf(Result.Err.class, replies.get(0).result()).toString().contains("READONLY"), replies::toString);
                assertEquals(Cmd.bulk("1"), replies.get(1).result());
            }
            assertTrue(log.warnings.stream().anyMatch(line -> line.startsWith("a flush failed at seq 2")), log.warnings::toString);
            assertEquals(0, FlushKit.checkpoint(log));
            LogOnTestDisk found = log.restart(true);
            assertEquals(Map.of("a", "at " + Expiry.NONE + ": 1"), FlushKit.content(found));
            assertEquals(List.of(), TableFiles.tables(found.disk), "the part of the table is removed");
        }
    }

    // ---- every call

    private static final String BIG = "v".repeat(600);
    /** Each has a log file of its own. The first is in a table, and the flush of the next four has log files to delete. */
    private static final Command[] BEFORE = {Cmd.set("a", BIG), Cmd.set("b", BIG), Cmd.set("a", BIG + 3), Cmd.set("c", BIG),
        Cmd.rpush("l", "x", "y")};
    private static final Command ACKNOWLEDGED = Cmd.incr("n");
    /** Executed while the flush runs, and neither written nor synced when it fails. */
    private static final Command[] PENDING = {Cmd.incr("n"), Cmd.lpop("l")};
    private static final int C = BEFORE.length + 1;

    /** @param disk below the gate of the test, above the one of {@link LogOnTestDisk} */
    private record Failed(FailingDisk disk, int firstCall, int lastCall, String table) {
    }

    /** Without the calls of the log thread, which ends its batch: it may still write, and begin a file and sync its name. */
    private static List<RecordingDisk.Call> callsOfFlushes(List<RecordingDisk.Call> calls, int from) {
        List<RecordingDisk.Call> ofFlushes = new ArrayList<>();
        for (int i = from - 1; i < calls.size(); i++) {
            RecordingDisk.Call call = calls.get(i);
            boolean ofTheLog = call.name().startsWith("wal-") ? call.kind() != Kind.DELETE
                    : call.kind() == Kind.SYNC_DIRECTORY && i > 0 && calls.get(i - 1).name().startsWith("wal-");
            if (!ofTheLog) {
                ofFlushes.add(call);
            }
        }
        return ofFlushes;
    }

    /** @param failAt the number of the call that fails, or 0 for none: then the calls are only counted */
    private static Failed runWithAFailure(LogLevel level, int failAt, List<Map<String, String>> states) throws Exception {
        AtomicReference<GatedDisk> outer = new AtomicReference<>();
        AtomicReference<FailingDisk> failing = new AtomicReference<>();
        AtomicReference<RecordingDisk> recording = new AtomicReference<>();
        MemtableLimits limits = new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE);
        LogOnTestDisk log = new LogOnTestDisk(new PowerLossDisk(), LogOnTestDisk.SMALL, LogLimits.of(level, LogOnTestDisk.NO_LIMIT), limits,
                below -> {
                    recording.set(new RecordingDisk(below));
                    failing.set(new FailingDisk(recording.get(), failAt, FailingDisk.Fault.ERROR));
                    outer.set(new GatedDisk(failing.get()));
                    return outer.get();
                });
        GatedDisk gate = outer.get();
        FailingDisk disk = failing.get();
        int first;
        int last;
        int atFailure;
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, BEFORE[0]);
            MemtableKit.freeze(h);
            FlushKit.awaitInstalled(log);
            FlushKit.run(h, Arrays.copyOfRange(BEFORE, 1, BEFORE.length));
            gate.hold(Kind.CREATE, "table-");
            MemtableKit.freeze(h);
            FlushKit.await("the flush has begun", () -> gate.heldCalls() == 1);
            FlushKit.run(h, ACKNOWLEDGED);
            gate.hold(Kind.WRITE, "wal-");
            Client c = h.client();
            c.send(PENDING);
            c.send(Cmd.get("n"), Cmd.get("b"));
            FlushKit.await("the log writes", () -> gate.heldCalls() == 2);
            h.sync();
            assertEquals(List.of(), c.replies());
            first = disk.calls() + 1;
            gate.release(Kind.CREATE);
            if (failAt == 0) {
                FlushKit.awaitInstalled(log);
                last = disk.calls();
                gate.release();
                c.awaitReplies(4, Harness.LIMIT);
                return new Failed(disk, first, last, null);
            }
            FlushKit.await("the failure of call " + failAt, () -> h.failurePoint() != 0);
            assertEquals(C + 1, h.failurePoint());
            atFailure = log.disk.calls();
            assertEquals(List.of(Cmd.uncertainWrite(C + 1), Cmd.uncertainWrite(C + 1), Cmd.uncertainDependent(C + 1), Cmd.bulk(BIG)),
                    Cmd.results(c.awaitReplies(4, Harness.LIMIT)), disk::failedCall);
            Client after = h.client();
            after.send(Cmd.set("a", "too late"), Cmd.get("n"), Cmd.lrange("l", 0, -1));
            assertEquals(List.of(Cmd.readOnly(C + 1), Cmd.bulk("1"), Cmd.array("x", "y")), Cmd.results(after.awaitReplies(3, Harness.LIMIT)));
            gate.release();
        }
        assertEquals(1, log.warnings.stream().filter(line -> line.startsWith("a flush failed at seq " + (C + 1))).count(), log.warnings::toString);
        assertEquals(List.of(), callsOfFlushes(recording.get().calls(), failAt), () -> "called after " + disk.failedCall());

        Set<Long> found = new TreeSet<>();
        Set<Long> checkpoints = new TreeSet<>();
        List<PowerLossDisk> left = new ArrayList<>(List.of(log.disk.afterProcessCrash()));
        log.disk.cutAt(log.disk.calls()).all(state -> left.add(state.disk()));
        int afterTheStop = left.size();
        log.disk.cutAt(atFailure).all(state -> left.add(state.disk()));
        for (int i = 0; i < left.size(); i++) {
            PowerLossDisk after = left.get(i);
            LogOnTestDisk next = new LogOnTestDisk(after, LogOnTestDisk.SMALL, LogLimits.of(level, LogOnTestDisk.NO_LIMIT), limits,
                    UnaryOperator.identity());
            long lastSeq = next.log.state().lastSeq();
            String what = level + ", " + disk.failedCall() + ", last seq " + lastSeq;
            // At everysec a power failure can take what was acknowledged and not synced yet: the one write behind the memtable.
            int kept = level == LogLevel.ALWAYS || i < afterTheStop ? C : C - 1;
            assertTrue(lastSeq >= kept && lastSeq <= C + PENDING.length, what);
            assertEquals(states.get((int) lastSeq), FlushKit.content(next), what);
            found.add(lastSeq);
            checkpoints.add(next.log.checkpoint());
            try (Harness h = FlushKit.start(next, Harness.START)) { // it takes writes and flushes again
                FlushKit.run(h, Cmd.set("again", "1"));
                MemtableKit.freeze(h);
                FlushKit.awaitInstalled(next);
                assertEquals(lastSeq + 1, FlushKit.checkpoint(next), what);
            }
            assertEquals(states.get((int) lastSeq).size() + 1, FlushKit.content(next.restart(true)).size(), what);
        }
        return new Failed(disk, first, 0, "%-8s | %-45s | OK to %d, UNCERTAIN %d and %d, then READONLY | last seq %s, K %s | %d".formatted(level,
                disk.failedCall(), C, C + 1, C + 2, found, checkpoints, left.size()));
    }

    /**
     * Each call of a flush, of its install and of the deletion fails once. The clients are told the truth, nothing is tried again, and
     * whatever a crash leaves then, the next start finds what they were told.
     */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void eachCallFailsOnce(LogLevel level) throws Exception {
        Command[] writes = Stream.of(BEFORE, new Command[] {ACKNOWLEDGED}, PENDING).flatMap(Stream::of).toArray(Command[]::new);
        List<Map<String, String>> states = FlushKit.statesAfter(writes);
        Failed counted = runWithAFailure(level, 0, states);
        Set<String> failed = new TreeSet<>();
        for (int call = counted.firstCall(); call <= counted.lastCall(); call++) {
            Failed run = runWithAFailure(level, call, states);
            assertEquals(counted.firstCall(), run.firstCall(), "the calls before are the same in each run");
            System.out.println("failed call | " + run.table());
            failed.add(run.disk().failedCall().replaceAll("[0-9]+", "N"));
        }
        assertEquals(Set.of("CREATE table-N.sst", "WRITE table-N.sst", "FORCE table-N.sst", "SYNC_DIRECTORY", "CREATE MANIFEST.tmp",
                "WRITE MANIFEST.tmp", "FORCE MANIFEST.tmp", "RENAME MANIFEST", "DELETE wal-N.log"), failed);
    }

    // ---- a stop

    private static final Duration SHORT = Duration.ofMillis(300);

    /** The calls of a flush at which it is stopped: a table, its sync, the manifest, the deletion, and the syncs of names. */
    private static final List<Map.Entry<Kind, String>> STOPS = List.of(Map.entry(Kind.WRITE, "table-"), Map.entry(Kind.FORCE, "table-"),
            Map.entry(Kind.SYNC_DIRECTORY, ""), Map.entry(Kind.FORCE, "MANIFEST"), Map.entry(Kind.RENAME, "MANIFEST"),
            Map.entry(Kind.DELETE, "wal-"));

    /**
     * A normal stop while a flush is in a call to the disk. If the call returns, the flush ends; if it does not, the stop ends at its
     * limit. In both cases every accepted write is answered with OK, also those that wait at the gate, and the next start has them.
     */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void aStopDuringAFlushEndsInTime(LogLevel level) throws Exception {
        Command[] writes = {Cmd.set("a", BIG), Cmd.set("b", BIG), Cmd.set("a", BIG + 3), Cmd.set("c", BIG), Cmd.rpush("l", "x")};
        List<Map<String, String>> states = FlushKit.statesAfter(writes);
        for (Map.Entry<Kind, String> at : STOPS) {
            for (boolean returns : new boolean[] {true, false}) {
                String what = level + ", " + at + (returns ? " returns" : " hangs");
                LogOnTestDisk log = new LogOnTestDisk(new PowerLossDisk(), LogOnTestDisk.SMALL,
                        LogLimits.of(level, LogOnTestDisk.NO_LIMIT).withCloseWithin(returns ? Harness.LIMIT : SHORT), FlushKit.EACH_WITH_GATE,
                        UnaryOperator.identity());
                Harness h = FlushKit.start(log, Harness.START);
                Client c = h.client();
                FlushKit.run(h, writes[0]);
                FlushKit.awaitInstalled(log);
                boolean gateCloses = !at.getKey().equals(Kind.SYNC_DIRECTORY); // the log's next file needs that call too
                int sent = gateCloses ? writes.length : 1;
                if (gateCloses) {
                    log.gate.hold(at.getKey(), at.getValue());
                    for (int i = 1; i < sent; i++) { // one after another: together they would all be written before the gate closes
                        c.send(writes[i]);
                        if (i < sent - 1) {
                            c.awaitReplies(i, Harness.LIMIT);
                        }
                    }
                    log.gate.awaitHeld();
                    if (at.getKey() != Kind.DELETE) { // by then the memtable is installed, and the gate may be open
                        FlushKit.await(what + ": the gate", log::isGateClosed);
                    }
                } else {
                    log.gate.hold(Kind.FORCE, "table-");
                    c.send(writes[1]);
                    log.gate.awaitHeld();
                    log.gate.hold(Kind.SYNC_DIRECTORY);
                    log.gate.release(Kind.FORCE);
                    log.gate.awaitHeld();
                    sent = 2;
                }
                CompletableFuture<Void> stop = CompletableFuture.runAsync(h::close);
                if (returns) {
                    FlushKit.await(what + ": the stop has begun", log.flusher()::isStopped);
                    log.gate.release();
                }
                stop.get(Harness.LIMIT.toSeconds(), TimeUnit.SECONDS);
                assertEquals(List.of(), h.fatals);
                int expected = sent;
                List<Result> replies = c.results();
                assertEquals(expected - 1, replies.size(), what);
                assertTrue(replies.stream().noneMatch(r -> r instanceof Result.Err), () -> what + ": " + replies);
                assertEquals(returns, log.warnings.isEmpty(), () -> what + ": " + log.warnings);
                assertEquals(states.get(expected), FlushKit.content(log.restart(true)), what);
                assertEquals(states.get(expected), FlushKit.content(log.restart(false)), what);
                if (!returns) { // the call ends after all, before the process does
                    log.gate.release();
                    assertTrue(log.flusher().join(System.nanoTime() + Harness.LIMIT.toNanos()), what);
                    assertEquals(states.get(expected), FlushKit.content(log.restart(true)), what);
                }
            }
        }
    }
}
