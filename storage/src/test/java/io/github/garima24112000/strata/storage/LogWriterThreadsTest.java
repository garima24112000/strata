package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.GatedDisk;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.faults.RecordingDisk.Call;
import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

/**
 * One thread writes the log while another syncs it (ADR-004, section 6). Each test holds the sync at the point where the
 * other thread's step matters, so the interleaving is the same in every run.
 */
class LogWriterThreadsTest {
    private final PowerLossDisk disk = new PowerLossDisk();
    private final GatedDisk gate = new GatedDisk(disk);
    private final RecordingDisk calls = new RecordingDisk(gate);
    private final LogWriter writer = start();

    private interface Step {
        void run() throws IOException;
    }

    private LogWriter start() {
        try {
            Started started = TestLog.start(calls); // files of 1,000 bytes: two of the records below
            started.append(400, 1);
            return started.writer();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static CompletableFuture<Void> onAnotherThread(Step step) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofPlatform().daemon(true).start(() -> {
            try {
                step.run();
                done.complete(null);
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    private CompletableFuture<Void> heldSync() throws InterruptedException {
        gate.hold();
        CompletableFuture<Void> sync = onAnotherThread(writer::syncWritten);
        gate.awaitHeld();
        return sync;
    }

    private void write(long seq) throws IOException {
        writer.append(Rec.of(seq, 400));
        writer.flush();
    }

    /** The write must also not wait for the sync: this test's thread makes both steps. */
    @Test
    void aRecordWrittenDuringASyncIsNotCountedAsSynced() throws Exception {
        CompletableFuture<Void> sync = heldSync();
        write(2);
        assertFalse(sync.isDone());
        assertEquals(new LogPosition(2, 2 * 445), writer.written());
        assertEquals(new LogPosition(0, 0), writer.synced());
        gate.release();
        sync.get();
        assertEquals(new LogPosition(1, 445), writer.synced(), "the sync began before record 2 was written");
        writer.syncWritten();
        assertEquals(writer.written(), writer.synced());
    }

    private long created() {
        return calls.calls().stream().filter(call -> call.kind() == Kind.CREATE).count();
    }

    /** Lets another thread write record 3, which needs a new file, while a sync of the old one runs. */
    private CompletableFuture<Void> newFileDuringASync() throws IOException {
        CompletableFuture<Void> next = onAnotherThread(() -> write(3));
        while (!writer.hasWaitingThread() && gate.heldCalls() < 2 && !next.isDone()) {
            Thread.onSpinWait();
        }
        assertTrue(writer.hasWaitingThread(), "the new file must wait for the running sync, not go on beside it");
        return next;
    }

    /** Planted W22. */
    @Test
    void aNewFileWaitsForARunningSync() throws Exception {
        write(2);
        CompletableFuture<Void> sync = heldSync();
        long before = created();
        CompletableFuture<Void> next = newFileDuringASync();
        assertEquals(before, created());
        gate.release();
        sync.get();
        next.get();
        assertEquals(before + 1, created());
        assertEquals(2, writer.segments());
        assertEquals(2, writer.synced().seq(), "the old file was synced before the new one");
        writer.syncWritten();
        assertEquals(TestLog.records(400, 3), TestLog.start(disk.afterPowerLoss()).records());
    }

    @Test
    void whoeverWaitedForASyncThatFailedDoesNotSync() throws Exception {
        write(2);
        CompletableFuture<Void> sync = heldSync();
        gate.failNext(Kind.FORCE);
        CompletableFuture<Void> next = newFileDuringASync();
        List<Call> before = calls.calls();
        int beforeOnTheDisk = gate.calls();
        gate.release();
        assertInstanceOf(IOException.class, failure(sync));
        Throwable refused = failure(next);
        assertInstanceOf(IllegalStateException.class, refused);
        assertTrue(refused.getMessage().contains("injected: FORCE failed"), "it says why: " + refused.getMessage());
        assertInstanceOf(IllegalStateException.class, failure(onAnotherThread(writer::syncWritten)));
        assertEquals(before, calls.calls());
        assertEquals(beforeOnTheDisk, gate.calls(), "no call after the failed sync");
        assertEquals(0, writer.synced().seq());
    }

    /** ADR-004, section 7: a failed write leaves what was written before it, which one ordinary sync can still save. */
    @Test
    void afterAFailedWriteWhatWasWrittenBeforeCanStillBeSynced() throws Exception {
        gate.failNext(Kind.WRITE);
        assertInstanceOf(IOException.class, failure(onAnotherThread(() -> write(2))));
        assertInstanceOf(IllegalStateException.class, failure(onAnotherThread(writer::sync)));
        writer.syncWritten();
        assertEquals(1, writer.synced().seq());
        assertEquals(TestLog.records(400, 1), TestLog.start(disk.afterPowerLoss()).records());
    }

    private static Throwable failure(CompletableFuture<Void> step) throws InterruptedException {
        try {
            step.get();
            throw new AssertionError("it did not fail");
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }
}
