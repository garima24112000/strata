package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TableFiles;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A list index that is written again after a pop, over tables (ADR-010, section 1, "Index reuse", with its steps). */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FlushIndexReuseTest {
    private static List<Result> list(LogOnTestDisk log) throws InterruptedException {
        try (Harness h = FlushKit.start(log, Harness.START)) {
            Client c = h.client();
            c.send(Cmd.lrange("l", 0, -1));
            return Cmd.results(c.awaitReplies(1, Harness.LIMIT));
        }
    }

    /** Planted M20. Steps 1 to 4 and 5b; also with the third flush finished before the second. */
    @Test
    void theNewestEntryAtAReusedIndexWins() throws Exception {
        for (boolean thirdFirst : List.of(false, true)) {
            LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, FlushKit.EACH);
            if (thirdFirst) {
                log.gate.hold(Kind.FORCE, TableFiles.name(2));
            }
            try (Harness h = FlushKit.start(log, Harness.START)) {
                FlushKit.run(h, Cmd.rpush("l", "a", "b"), Cmd.lpop("l"), Cmd.lpush("l", "z"));
                if (thirdFirst) {
                    log.flusher().await(f -> f.written() == 2 && !f.isInstalling());
                    assertEquals(1, FlushKit.checkpoint(log));
                    log.gate.release();
                }
                FlushKit.awaitInstalled(log);
                assertEquals(3, FlushKit.checkpoint(log));
            }
            assertEquals(List.of(Cmd.array("z", "b")), list(log.restart(true)), thirdFirst ? "the third flush first" : "in order");
        }
    }

    /** The same where the pop and the pushes are in one memtable, whose runs overlap, above an older table and without one. */
    @Test
    void theNewestRunOfAMemtableWins() throws Exception {
        for (int perTable : new int[] {1, 6}) {
            LogOnTestDisk log = LogOnTestDisk.create(LogLevel.ALWAYS, new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE));
            try (Harness h = FlushKit.start(log, Harness.START)) {
                Command[] commands = {Cmd.rpush("l", "a", "b"), Cmd.lpop("l"), Cmd.lpush("l", "z", "y"), Cmd.lpop("l", 2), Cmd.lpush("l", "x"),
                    Cmd.rpush("l", "c")};
                for (int i = 0; i < commands.length; i++) {
                    FlushKit.run(h, commands[i]);
                    if (i + 1 == perTable || i + 1 == commands.length) {
                        MemtableKit.freeze(h);
                    }
                }
                FlushKit.awaitInstalled(log);
                assertEquals(6, FlushKit.checkpoint(log));
            }
            assertEquals(List.of(Cmd.array("x", "b", "c")), list(log.restart(true)));
        }
    }

    /** Steps 5a and 6a: the push was not synced when the power failed. The next push takes its seq and its index. */
    @Test
    void aPowerFailureAfterTheFlushKeepsThePopAndLosesOnlyThePush() throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC, FlushKit.EACH);
        try (Harness h = FlushKit.start(log, Harness.START)) {
            FlushKit.run(h, Cmd.rpush("l", "a", "b"), Cmd.lpop("l"));
            FlushKit.awaitInstalled(log);
            log.gate.hold(Kind.FORCE, "wal-");
            FlushKit.run(h, Cmd.lpush("l", "z"));
            LogOnTestDisk after = log.restart(true);
            assertEquals(2, after.log.checkpoint());
            try (Harness h2 = FlushKit.start(after, Harness.START)) {
                Client c = h2.client();
                c.send(Cmd.lrange("l", 0, -1), Cmd.lpush("l", "y"), Cmd.lrange("l", 0, -1));
                List<Reply> replies = c.awaitReplies(3, Harness.LIMIT);
                assertEquals(List.of(Cmd.array("b"), Cmd.integer(2), Cmd.array("y", "b")), Cmd.results(replies));
                assertEquals(3, replies.get(1).seq(), "the seq of the lost push");
                FlushKit.awaitInstalled(after);
            }
            assertEquals(3, FlushKit.checkpoint(after));
            assertEquals(List.of(Cmd.array("y", "b")), list(after.restart(true)));
            log.gate.release();
        }
    }
}
