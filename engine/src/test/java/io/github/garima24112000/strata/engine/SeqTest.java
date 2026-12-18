package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.ping;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-003, invariant 1: seqs go only to commands that change data, in execution order, no gaps. */
class SeqTest {

    @Test
    void seqsAreGivenOnlyToCommandsThatChangeData() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("a", "1"), get("a"), del("missing"), ping(), del("a"), exists("a"), set("b", "2"), del("a", "b"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            List<Reply> replies = a.replies();
            assertEquals(List.of(1L, 0L, 0L, 0L, 2L, 0L, 3L, 4L), replies.stream().map(Reply::seq).toList());
            assertEquals(List.of(1L, 1L, 1L, 1L, 2L, 2L, 3L, 4L), replies.stream().map(Reply::position).toList(),
                    "a write's position is its seq; any other command's is the last assigned seq");
            assertEquals(List.of(1L, 2L, 3L, 4L), h.stage.submittedSeqs());
            assertEquals(4, h.lastAssigned());
            assertEquals(integer(1), replies.get(7).result(), "DEL a b: a was already deleted");
        }
    }

    @Test
    void aKeyNamedTwiceInDeleteIsDeletedOnceUnderOneSeq() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("a", "1"), set("b", "2"), del("a", "a", "b"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, Result.OK, integer(2)), a.results());
            assertEquals(List.of(1L, 2L, 3L), h.stage.submittedSeqs(), "one seq for the whole DEL");
            assertEquals(0, h.committedSize());
        }
    }
}
