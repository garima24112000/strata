package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bytes;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.mset;
import static io.github.garima24112000.strata.engine.Cmd.readOnly;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setEx;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-009, section 7: {@code MSET} as one logical write. */
class MsetTest {

    /** The committed value of {@code key} as a string, or null. */
    private static String committed(Harness h, String key) {
        StoreView.Entry e = h.committedEntry(key);
        return e == null ? null : new String(e.value(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * One seq, one record with one {@code Put} per key at the command's time, one reply, released
     * after that record commits; an {@code MSET} that changes no value still gets its seq.
     */
    @Test
    void oneSeqOneRecordOneReply() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(mset("a", "1", "b", "22", "c", "333"));
            h.sync();
            assertEquals(List.of(), c.replies(), "held until its record commits");
            assertEquals(List.of(1L), h.stage.submittedSeqs());
            CommitRecord r = h.submitted().get(0);
            assertEquals(1, r.seq());
            assertEquals(Harness.START, r.time());
            assertEquals(3, r.effects().size());
            for (int i = 0; i < 3; i++) {
                Effect.Put p = (Effect.Put) r.effects().get(i);
                assertEquals(key(List.of("a", "b", "c").get(i)), p.key());
                assertArrayEquals(bytes(List.of("1", "22", "333").get(i)), p.value());
                assertEquals(Expiry.NONE, p.at());
            }
            assertEquals(WriteCharge.PER_WRITE + 3L * WriteCharge.PER_KEY + 1 + 1 + 1 + 2 + 1 + 3, r.bytes(),
                    "one charge per write, one per key, every key and value");
            assertEquals(List.of(1L, 1L, 1L), List.of(h.overlaySeq("a"), h.overlaySeq("b"), h.overlaySeq("c")));
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK), c.results());
            assertEquals(1, c.replies().get(0).seq());

            c.send(mset("a", "1", "b", "22", "c", "333"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(2, c.replies().get(1).seq(), "unchanged values still get a seq, like SET");
            assertEquals(List.of(1L, 2L), h.stage.submittedSeqs());
        }
    }

    /**
     * Redis keeps the last value of a repeated key (observed): one {@code Put} per distinct key, in
     * the order of last occurrence (planted E14 keeps the first value).
     */
    @Test
    void aKeyNamedTwiceTakesItsLastValue() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(mset("a", "1", "b", "2", "a", "3"), mget("a", "b", "a"));
            h.sync();
            CommitRecord r = h.submitted().get(0);
            assertEquals(List.of(key("b"), key("a")), r.effects().stream().map(Effect::key).toList(),
                    "one effect per distinct key, in the order of last occurrence");
            assertArrayEquals(bytes("3"), ((Effect.Put) r.effects().get(1)).value());
            assertEquals(WriteCharge.PER_WRITE + 2L * WriteCharge.PER_KEY + 1 + 1 + 1 + 1, r.bytes(), "a repeated key is staged and charged once");
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, array("3", "2", "3")), c.results());
            assertEquals("3", committed(h, "a"));
            assertEquals("2", committed(h, "b"));
        }
    }

    /**
     * A failure never leaves part of an {@code MSET} committed. Failing at its own seq: every key
     * keeps its old value, the {@code MSET} is uncertain, and so is a read of any one of its keys.
     * Failing at the next seq: every key has its new value. (Planted E3 writes one seq per key, so a
     * failure at the second key's seq leaves the first key new and the others old.)
     */
    @Test
    void failureInsideAnMsetLeavesNoKeySet() {
        try (Harness h = new Harness()) {
            Client w = h.client();
            w.send(mset("a", "old", "b", "old", "c", "old")); // seq 1
            h.sync();
            h.stage.releaseAll();
            h.sync();
            w.send(mset("a", "new", "b", "new", "c", "new")); // seq 2
            Client r = h.client();
            r.send(get("c"));
            h.sync();
            h.stage.failNow(); // failed from 2
            h.sync();
            assertEquals(List.of(Result.OK, uncertainWrite(2)), w.results());
            assertEquals(List.of(uncertainDependent(2)), r.results(), "it read one key of the failed MSET");
            Client after = h.client();
            after.send(mget("a", "b", "c"));
            h.sync();
            assertEquals(List.of(array("old", "old", "old")), after.results());
            assertEquals(List.of("old", "old", "old"), List.of(committed(h, "a"), committed(h, "b"), committed(h, "c")));
        }
        try (Harness h = new Harness()) {
            Client w = h.client();
            w.send(mset("a", "old", "b", "old", "c", "old")); // seq 1
            h.sync();
            h.stage.releaseAll();
            h.sync();
            w.send(mset("a", "new", "b", "new", "c", "new"), set("z", "after")); // seqs 2, 3
            h.sync();
            h.stage.releaseThrough(2);
            h.stage.failNow(); // failed from 3
            h.sync();
            assertEquals(List.of(Result.OK, Result.OK, uncertainWrite(3)), w.results());
            Client after = h.client();
            after.send(mget("a", "b", "c", "z"));
            h.sync();
            assertEquals(List.of(array("new", "new", "new", null)), after.results());
            assertEquals(List.of("new", "new", "new"), List.of(committed(h, "a"), committed(h, "b"), committed(h, "c")));
        }
    }

    /** {@code MSET} clears an existing TTL, as {@code SET} does (observed in Redis). */
    @Test
    void msetClearsTtls() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setEx("a", "v", 100), setEx("b", "v", 100), mset("a", "x", "c", "y"), ttl("a"), ttl("b"), ttl("c"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, Result.OK, Result.OK, integer(-1), integer(100), integer(-1)), c.results());
            assertEquals(Expiry.NONE, h.committedEntry("a").at());
            assertEquals(1, h.volatileCount(), "only b keeps its expiry");
        }
    }

    /** After a failure, {@code MSET} is rejected with {@code -READONLY}: no seq, no record. */
    @Test
    void readOnlyRejectsMset() {
        try (Harness h = new Harness()) {
            h.commitInitial("a", "v1", 1);
            Client c = h.client();
            c.send(set("a", "v2"));
            h.sync();
            h.stage.failNow(); // failed from 2
            c.send(mset("a", "x", "b", "y"), mget("a", "b"));
            h.sync();
            assertEquals(List.of(uncertainWrite(2), readOnly(2), array("v1", null)), c.results());
            assertEquals(0, c.replies().get(1).seq());
            assertEquals(List.of(1L, 2L), h.stage.submittedSeqs());
            assertEquals(2, h.lastAssigned());
        }
    }
}
