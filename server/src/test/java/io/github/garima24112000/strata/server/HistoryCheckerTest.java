package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The checker accepts valid histories and rejects the mistakes it exists to catch. */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class HistoryCheckerTest {
    private static Key k(String s) {
        return Key.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private static Command set(String key, String value) {
        return new Command.Set(k(key), value.getBytes(StandardCharsets.UTF_8));
    }

    private static Command get(String key) {
        return new Command.Get(k(key));
    }

    private static Result bulk(String v) {
        return new Result.Bulk(v.getBytes(StandardCharsets.UTF_8));
    }

    private static final Result UNCERTAIN_W = new Result.Err("UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown");
    private static final Result UNCERTAIN_D = new Result.Err("UNCERTAIN persistence failed at seq 2; this reply depended on a write at or after it");

    @Test
    void aValidHistoryWithAFailurePasses() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), UNCERTAIN_W, 2, 2),
                new Op(1, 0, get("k"), UNCERTAIN_D, 0, 2),
                new Op(1, 1, get("k"), bulk("v1"), 0, 2), // read-only mode: state at F - 1
                new Op(1, 2, new Command.Del(List.of(k("k"))),
                        new Result.Err("READONLY persistence failed at seq 2; no writes are accepted until restart"), 0, 2));
        assertEquals(List.of(), HistoryChecker.check(ops, 2));
    }

    @Test
    void aValueWrittenAtOrAfterTheFailureIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), UNCERTAIN_W, 2, 2),
                new Op(1, 0, get("k"), bulk("v2"), 0, 2));
        List<String> problems = HistoryChecker.check(ops, 2);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Bulk[v2]"), problems.get(0));
    }

    @Test
    void aStaleReadAndAPositionGoingBackAreCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), Result.OK, 2, 2),
                new Op(1, 0, get("k"), bulk("v1"), 0, 2),
                new Op(1, 1, get("k"), bulk("v1"), 0, 1));
        List<String> problems = HistoryChecker.check(ops, 0);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("received Bulk[v1], expected one of [Bulk[v2]]"), problems.toString());
        assertTrue(problems.get(1).contains("position went back"), problems.toString());
    }

    @Test
    void aGapInSeqsIsCaught() {
        List<Op> ops = List.of(
                new Op(0, 0, set("k", "v1"), Result.OK, 1, 1),
                new Op(0, 1, set("k", "v2"), Result.OK, 3, 3));
        assertEquals(List.of("seqs are not exactly 1..3: [1, 3]"), HistoryChecker.check(ops, 0));
    }
}
