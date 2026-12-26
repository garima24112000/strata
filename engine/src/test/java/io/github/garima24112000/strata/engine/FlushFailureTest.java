package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TableFiles;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Failures of the log and of a flush (ADR-011, sections 2 and 9). Every call of a flush that can fail comes in step 8.6. */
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
                while (h.failurePoint() == 0) {
                    Thread.sleep(1);
                }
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

    /** The first failed call of a flush ends the writes, as one of the log does; nothing acknowledged is lost. */
    @Test
    void aFailedFlushMakesTheNodeReadOnly() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            LogOnTestDisk log = LogOnTestDisk.create(level, FlushKit.EACH);
            log.gate.failNext(Kind.WRITE, "table-");
            try (Harness h = FlushKit.start(log, Harness.START)) {
                FlushKit.run(h, Cmd.set("a", "1"));
                while (h.failurePoint() == 0) {
                    Thread.sleep(1);
                }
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
}
