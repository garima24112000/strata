package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bytes;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Records carry their command's time (ADR-009, E-4); staged bytes and most-staged bytes (section 6). */
class CommitRecordTest {
    /** The fixed charges as numbers, so that a change of one is seen here (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;
    private static final long ELEMENT = 48;

    @Test
    void recordTimesNeverDecrease() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(Cmd.set("a", "1"));
            h.sync();
            h.clock.advance(1_000);
            c.send(Cmd.setPx("b", "2", 50));
            h.sync();
            h.clock.back(600); // the clock goes back: the floor holds
            c.send(Cmd.del("a"), Cmd.expire("b", 10));
            h.sync();
            h.clock.advance(5_000);
            c.send(Cmd.persist("b"));
            h.sync();
            List<CommitRecord> records = h.submitted();
            long s = Harness.START;
            assertEquals(List.of(s, s + 1_000, s + 1_000, s + 1_000, s + 5_400), records.stream().map(CommitRecord::time).toList());
            for (int i = 1; i < records.size(); i++) {
                assertTrue(records.get(i).time() >= records.get(i - 1).time());
            }
        }
    }

    @Test
    void stagedBytesCountTheFixedChargeKeyValueAndEightBytesForAnExpiry() {
        assertEquals(KEY + 3 + 5, new Effect.Put(key("key"), bytes("value"), Expiry.NONE).stagedBytes());
        assertEquals(KEY + 3 + 5 + 8, new Effect.Put(key("key"), bytes("value"), 123).stagedBytes());
        assertEquals(KEY + 3, new Effect.Delete(key("key")).stagedBytes());
        assertEquals(KEY + 3 + 8, new Effect.Expire(key("key"), 123).stagedBytes());
        assertEquals(KEY + 3 + 8, new Effect.Expire(key("key"), Expiry.NONE).stagedBytes());
        ListHeader header = new ListHeader(1, 0, 2, Expiry.NONE);
        assertEquals(KEY + 3 + 33, new Effect.ListWrite(key("key"), header).stagedBytes());
        assertEquals(KEY + 3 + 41 + 2 * ELEMENT + 5, new Effect.ListWrite(key("key"), header, 0, new byte[][] {bytes("ab"), bytes("cde")}).stagedBytes());
    }

    @Test
    void mostStagedBytesBoundWhatEachCommandCanStage() {
        assertEquals(WRITE + KEY + 1 + 1, Cmd.set("k", "v").mostStagedBytes());
        assertEquals(WRITE + KEY + 1 + 1 + 8, Cmd.setPx("k", "v", 10).mostStagedBytes());
        assertEquals(WRITE + KEY + 1 + 33, Cmd.expire("k", 10).mostStagedBytes(), "a list's expiry is written with its header (ADR-010, section 6)");
        assertEquals(WRITE + KEY + 1 + 33, Cmd.persist("k").mostStagedBytes());
        assertEquals(WRITE + KEY + 1 + 41 + 2 * ELEMENT + 3, Cmd.lpush("k", "a", "bc").mostStagedBytes());
        assertEquals(WRITE + KEY + 1 + 33, Cmd.lpop("k", 1_000).mostStagedBytes());
        assertEquals(WRITE + 2 * KEY + 2, Cmd.del("a", "b").mostStagedBytes());
        assertEquals(WRITE + 2 * KEY + 4, Cmd.mset("a", "1", "b", "2").mostStagedBytes());
        assertEquals(WRITE + KEY + 1 + 20 + 8, Cmd.incrby("k", 1).mostStagedBytes());
        assertEquals(0, Cmd.get("k").mostStagedBytes());
    }

    @Test
    void aWriteStagesItsEffectsBytesAndTheChargePerWrite() {
        try (Harness h = new Harness()) {
            TicketTest.RecordingTicket plain = new TicketTest.RecordingTicket();
            TicketTest.RecordingTicket timed = new TicketTest.RecordingTicket();
            TicketTest.RecordingTicket expire = new TicketTest.RecordingTicket();
            Client c = h.client();
            h.executor.submit(c.session, Cmd.set("k", "vv"), plain);
            h.executor.submit(c.session, Cmd.setPx("k", "vv", 100), timed);
            h.executor.submit(c.session, Cmd.pexpire("k", 500), expire);
            h.sync();
            assertEquals(WRITE + KEY + 3, plain.stagedBytes());
            assertEquals(WRITE + KEY + 3 + 8, timed.stagedBytes());
            assertEquals(WRITE + KEY + 1 + 8, expire.stagedBytes());
        }
    }
}
