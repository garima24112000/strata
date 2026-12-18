package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-003, section 3: several pending writes to one key move into committed state in seq order. */
class CommitOrderTest {

    /** The table in section 3, with seqs 2 to 4 in place of 11 to 13. */
    @Test
    void twoPendingWritesToOneKeyCommitInSeqOrder() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(set("k", "v2"), set("k", "v3"), del("k"));
            h.sync();
            assertEquals(List.of(2L, 3L, 4L), h.view(StoreView::pendingSeqs));
            assertEquals(4, h.overlaySeq("k"));
            assertNull(h.view(v -> v.overlay().get(key("k")).value()), "the latest pending entry is the delete");
            assertEquals("v1", text(h.view(v -> v.committed().get(key("k")))));

            h.stage.releaseThrough(2);
            h.sync();
            assertEquals("v2", text(h.view(v -> v.committed().get(key("k")))), "seq 2's own value, not the latest");
            assertEquals(4, h.overlaySeq("k"), "later pending writes keep the key in the overlay");
            assertEquals(List.of(3L, 4L), h.view(StoreView::pendingSeqs));

            h.stage.failNow(); // failed from 3
            h.sync();
            b.send(get("k"));
            h.sync();
            assertEquals(List.of(bulk("v2")), b.results());
        }
    }

    @Test
    void committingThroughTheLastWriteEmptiesTheOverlay() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v1", 1);
            Client a = h.client();
            a.send(set("k", "v2"), set("k", "v3"), del("k"), set("j", "x"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(0, h.overlaySize());
            assertEquals(List.of(), h.view(StoreView::pendingSeqs));
            assertNull(h.view(v -> v.committed().get(key("k"))));
            assertEquals("x", text(h.view(v -> v.committed().get(key("j")))));
        }
    }

    @Test
    void aMultiKeyDeleteCommitsAsOneStep() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("a", "1"), set("b", "2"));
            h.sync();
            h.stage.releaseAll();
            a.send(del("a", "b"));
            h.sync();
            assertEquals(2, h.committedSize(), "the delete is still pending");
            h.stage.releaseThrough(3);
            h.sync();
            assertEquals(0, h.committedSize());
        }
    }
}
