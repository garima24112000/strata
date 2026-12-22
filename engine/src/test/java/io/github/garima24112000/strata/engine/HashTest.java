package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hget;
import static io.github.garima24112000.strata.engine.Cmd.hgetall;
import static io.github.garima24112000.strata.engine.Cmd.hlen;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.mset;
import static io.github.garima24112000.strata.engine.Cmd.pairs;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-010, section 5: the hash commands, and the existing commands on a hash. */
class HashTest {

    /** Sends the commands on one session, first against pending state, and commits; returns the results. */
    private static List<Result> run(Harness h, Command... commands) {
        Client c = h.client();
        c.send(commands);
        h.sync();
        h.stage.releaseAll();
        h.sync();
        return c.results();
    }

    /** Planted T11. The same with the hash pending (one run) and committed (three). */
    @Test
    void hsetCountsOnlyNewFields() {
        List<Result> expected = List.of(integer(2), integer(1), integer(0), integer(1));
        Command[] sets = {hset("h", "a", "1", "b", "2"), hset("h", "a", "9", "c", "3"), hset("h", "a", "9"),
                hset("h", "d", "1", "d", "2")};
        try (Harness h = new Harness()) {
            assertEquals(expected, run(h, sets));
            assertEquals(Map.of("a", "9", "b", "2", "c", "3", "d", "2"), pairs(run(h, hgetall("h")).get(0)));
        }
        try (Harness h = new Harness()) {
            assertEquals(expected, java.util.Arrays.stream(sets).map(s -> run(h, s).get(0)).toList());
            assertEquals(List.of(integer(4), bulk("2")), run(h, hlen("h"), hget("h", "d")));
        }
    }

    /** Planted T12. */
    @Test
    void hdelCountsAFieldOnce() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(3), integer(1), integer(2)),
                    run(h, hset("h", "a", "1", "b", "2", "c", "3"), hdel("h", "a", "a", "nofield"), hlen("h")));
            assertEquals(List.of(integer(1), integer(1)), run(h, hdel("h", "b", "b"), hlen("h")));
        }
    }

    @Test
    void absentKeysAndFields() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(Result.NIL, array(), integer(0), integer(0)),
                    run(h, hget("h", "f"), hgetall("h"), hlen("h"), hdel("h", "f")));
            assertEquals(List.of(integer(1), Result.NIL), run(h, hset("h", "f", "v"), hget("h", "g")));
        }
    }

    @Test
    void emptyAndBinaryFieldsAndValues() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(2), bulk(""), bulk("x")), run(h, hset("h", "", "x", "e", ""), hget("h", "e"), hget("h", "")));
            byte[] every = new byte[256];
            for (int i = 0; i < 256; i++) {
                every[i] = (byte) i;
            }
            Client c = h.client();
            c.send(new Command.HashSet(key("b"), new Key[] {Key.of(every)}, new byte[][] {every}), hgetall("b"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            Result.Array all = (Result.Array) c.results().get(1);
            org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[][] {every, every}, all.values());
        }
    }

    /** G-4: an HDEL that removes nothing gets no seq and stages nothing; an HSET of equal values gets one. */
    @Test
    void onlyCommandsThatChangeSomethingGetASeq() {
        try (Harness h = new Harness()) {
            run(h, hset("h", "a", "1"));
            run(h, hdel("h", "x"), hdel("none", "a"), hget("h", "a"), hgetall("h"), hlen("h"));
            assertEquals(1, h.lastAssigned());
            run(h, hset("h", "a", "1"));
            assertEquals(2, h.lastAssigned());
        }
    }

    /** L-1: a write stages its header and its own fields, each once, whatever the size of the hash. */
    @Test
    void aWriteStagesOnlyWhatItChanges() {
        try (Harness h = new Harness()) {
            run(h, hset("h", "a", "1", "b", "2", "c", "3", "d", "4"));
            Client c = h.client();
            c.send(hset("h", "b", "x", "e", "5", "b", "y"), hdel("h", "a", "zz", "a"));
            h.sync();
            Effect.HashWrite set = (Effect.HashWrite) h.submitted().get(1).effects().get(0);
            assertEquals(new HashHeader(1, 5, Expiry.NONE), set.header());
            assertEquals(List.of(key("b"), key("e")), List.of(set.fields()));
            assertEquals(List.of("y", "5"), java.util.Arrays.stream(set.values()).map(Cmd::text).toList());
            Effect.HashWrite del = (Effect.HashWrite) h.submitted().get(2).effects().get(0);
            assertEquals(new HashHeader(1, 4, Expiry.NONE), del.header());
            assertEquals(List.of(key("a")), List.of(del.removed()));
            assertEquals(0, del.fields().length);
        }
    }

    /** L-4: a hash is never empty; the last field takes the key with it. */
    @Test
    void removingTheLastFieldDeletesTheKey() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(2), integer(2), integer(0), integer(0), array()),
                    run(h, hset("h", "a", "1", "b", "2"), hdel("h", "b", "a"), exists("h"), hlen("h"), hgetall("h")));
            assertEquals(new Effect.Delete(key("h")), h.submitted().get(1).effects().get(0));
            assertNull(h.committedEntry("h"));
            assertEquals(List.of(integer(1), integer(1)), run(h, hset("h", "a", "1"), rpush("l", "x")));
            assertEquals(3, h.committedEntry("h").hash().generation());
        }
    }

    @Test
    void stringCommandsReplaceAHashAndDelRemovesIt() {
        try (Harness h = new Harness()) {
            assertEquals(List.of(integer(1), integer(1), Result.OK, bulk("s"), Result.OK, array("m"), integer(2)),
                    run(h, hset("a", "f", "1"), hset("b", "f", "1"), set("a", "s"), get("a"), mset("b", "m"), mget("b"),
                            del("a", "b")));
            assertEquals(List.of(integer(1), integer(1), integer(1), array("x")),
                    run(h, hset("c", "f", "1"), del("c"), rpush("c", "x"), lrange("c", 0, -1)));
        }
    }

    /** A large hash, so that its table grows many times, against a plain map. */
    @Test
    void manyFields() {
        try (Harness h = new Harness()) {
            Map<String, String> expected = new java.util.TreeMap<>();
            String[] all = new String[20_000];
            for (int i = 0; i < 10_000; i++) {
                all[2 * i] = "field" + i;
                all[2 * i + 1] = "v" + i;
                expected.put("field" + i, "v" + i);
            }
            assertEquals(List.of(integer(10_000)), run(h, hset("h", all)));
            Client c = h.client();
            for (int i = 0; i < 10_000; i += 7) {
                c.send(hdel("h", "field" + i), hset("h", "new" + i, "n"));
                expected.remove("field" + i);
                expected.put("new" + i, "n");
            }
            c.send(hgetall("h"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(expected, pairs(c.results().getLast()));
            assertEquals(0, h.overlaySize());
            assertEquals(expected, pairs(run(h, hgetall("h")).get(0)));
        }
    }
}
