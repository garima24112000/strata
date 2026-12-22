package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.exists;
import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hget;
import static io.github.garima24112000.strata.engine.Cmd.hgetall;
import static io.github.garima24112000.strata.engine.Cmd.hlen;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.llen;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.pairs;
import static io.github.garima24112000.strata.engine.Cmd.persist;
import static io.github.garima24112000.strata.engine.Cmd.pexpire;
import static io.github.garima24112000.strata.engine.Cmd.pttl;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.ttl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-010, section 4: the expiry of lists and hashes belongs to the key. The clock stands still. */
class CollectionExpiryTest {
    private static final long TTL = 100_000;

    /** Sends on a new session; with {@code commit}, commits everything. */
    private static List<Result> run(Harness h, boolean commit, Command... commands) {
        Client c = h.client();
        c.send(commands);
        h.sync();
        if (commit) {
            h.stage.releaseAll();
            h.sync();
        }
        return c.results();
    }

    /** Planted T14. Each write alone, over a committed and over a pending value. */
    @Test
    void writesKeepTheTtl() {
        Map<Command, Command> writes = new LinkedHashMap<>(); // the write, and what creates its key
        Command list = rpush("k", "a", "b", "c");
        Command hash = hset("k", "f", "1", "g", "2", "i", "3");
        for (Command w : List.of(lpush("k", "x"), rpush("k", "x"), lpop("k"), rpop("k"), lpop("k", 2), rpop("k", 2))) {
            writes.put(w, list);
        }
        for (Command w : List.of(hset("k", "f", "9"), hset("k", "new", "1"), hdel("k", "f"), hdel("k", "f", "g"))) {
            writes.put(w, hash);
        }
        writes.forEach((write, create) -> {
            for (boolean committed : new boolean[] {true, false}) {
                try (Harness h = new Harness()) {
                    run(h, committed, create, pexpire("k", TTL));
                    List<Result> r = run(h, true, write, pttl("k"));
                    assertEquals(integer(TTL), r.get(1), write + " changed the TTL");
                    assertEquals(Harness.START + TTL, h.committedEntry("k").at(), write + " changed the stored expiry");
                    assertEquals(1, h.volatileCount());
                }
            }
        });
    }

    /**
     * Planted T15: emptied by a pop, by HDEL, or deleted; a new value of either type has no TTL. The old value
     * and its removal are each committed or pending when the next step runs.
     */
    @Test
    void aListCreatedAgainHasNoTtl() {
        for (int mode = 0; mode < 4; mode++) {
            try (Harness h = new Harness()) {
                run(h, (mode & 1) != 0, rpush("l", "a"), expire("l", 100), hset("h", "f", "v"), expire("h", 100), rpush("d", "a"),
                        expire("d", 100));
                run(h, (mode & 2) != 0, lpop("l"), hdel("h", "f"), del("d"));
                List<Result> r = run(h, true, rpush("l", "z"), ttl("l"), hset("h", "f", "z"), ttl("h"), hset("d", "f", "z"), ttl("d"));
                assertEquals(List.of(integer(1), integer(-1), integer(1), integer(-1), integer(1), integer(-1)), r, "mode " + mode);
                assertEquals(0, h.volatileCount());
            }
        }
    }

    @Test
    void setReplacesTheValueAndItsTtl() {
        try (Harness h = new Harness()) {
            run(h, true, rpush("l", "a"), expire("l", 100), hset("h", "f", "v"), expire("h", 100));
            assertEquals(List.of(Result.OK, integer(-1), Result.OK, integer(-1), bulk("s")),
                    run(h, true, set("l", "s"), ttl("l"), set("h", "s"), ttl("h"), get("h")));
            assertEquals(0, h.volatileCount());
        }
    }

    /** EXPIRE and PERSIST write the header only: one small effect, whatever the size. */
    @Test
    void expireAndPersistStageTheHeaderOnly() {
        try (Harness h = new Harness()) {
            run(h, true, rpush("l", "a", "b"), hset("h", "f", "1", "g", "2"));
            assertEquals(List.of(integer(1), integer(1), integer(1), integer(1)),
                    run(h, true, pexpire("l", TTL), pexpire("h", TTL), persist("l"), persist("h")));
            List<Effect> effects = new ArrayList<>();
            h.submitted().subList(2, 6).forEach(r -> effects.addAll(r.effects()));
            Effect.ListWrite l = (Effect.ListWrite) effects.get(0);
            Effect.HashWrite hw = (Effect.HashWrite) effects.get(1);
            assertEquals(new ListHeader(1, 0, 2, Harness.START + TTL), l.header());
            assertEquals(0, l.elements().length);
            assertEquals(new HashHeader(2, 2, Harness.START + TTL), hw.header());
            assertEquals(0, hw.fields().length + hw.removed().length);
            assertEquals(Expiry.NONE, ((Effect.HashWrite) effects.get(3)).header().at());
            assertEquals(List.of(array("a", "b"), integer(2)), run(h, true, lrange("l", 0, -1), hlen("h")));
        }
    }

    @Test
    void anExpiryInThePastDeletes() {
        try (Harness h = new Harness()) {
            run(h, true, rpush("l", "a", "b"), hset("h", "f", "1", "g", "2"));
            assertEquals(List.of(integer(1), integer(1), integer(0)), run(h, true, expire("l", -1), expire("h", 0), exists("l", "h")));
            assertEquals(new Effect.Delete(key("l")), h.submitted().get(2).effects().get(0));
            assertEquals(new Effect.Delete(key("h")), h.submitted().get(3).effects().get(0));
        }
    }

    /** Past its expiry a list or hash is absent to every command, committed or pending, and starts anew. */
    @Test
    void anExpiredValueIsAbsent() {
        for (boolean committed : new boolean[] {true, false}) {
            try (Harness h = new Harness()) {
                run(h, committed, rpush("l", "a"), pexpire("l", 50), hset("h", "f", "v"), pexpire("h", 50));
                h.clock.advance(50);
                List<Result> last = run(h, false, exists("l", "h"));
                assertEquals(committed ? List.of(integer(2)) : List.of(), last, "live at its last millisecond; pending, so held");
                h.clock.advance(1);
                List<Result> r = run(h, true, llen("l"), lrange("l", 0, -1), lpop("l"), hlen("h"), hget("h", "f"), hgetall("h"),
                        hdel("h", "f"), ttl("l"), ttl("h"), rpush("l", "z"), ttl("l"), hset("h", "g", "z"), ttl("h"));
                assertEquals(List.of(integer(0), array(), Result.NIL, integer(0), Result.NIL, array(), integer(0), integer(-2),
                        integer(-2), integer(1), integer(-1), integer(1), integer(-1)), r);
                assertEquals(Map.of("g", "z"), pairs(run(h, true, hgetall("h")).get(0)));
                assertEquals(0, h.volatileCount());
            }
        }
    }

    /** Section 4's example, E-5: a write executed while the value lived still needs its other elements. */
    @Test
    void anExpiredValueStaysWhileAPendingWriteNeedsIt() {
        for (Command[] c : new Command[][] {{rpush("k", "a"), rpush("k", "b"), lrange("k", 0, -1)},
                {hset("k", "a", "1"), hset("k", "b", "2"), hgetall("k")}}) {
            try (Harness h = new Harness()) {
                run(h, true, c[0], pexpire("k", 50));
                Client client = h.client();
                client.send(c[1], persist("k"));
                h.sync();
                h.clock.advance(1_000);
                h.slices(5);
                run(h, false, exists("k")); // lazy expiry must not remove it either
                assertNotNull(h.committedEntry("k"), "removed while a pending write builds on it");
                h.stage.releaseAll();
                h.sync();
                assertEquals(List.of(integer(c[1] instanceof Command.Push ? 2 : 1), integer(1)), client.results());
                Result all = run(h, true, c[2]).get(0);
                if (c[1] instanceof Command.Push) {
                    assertEquals(array("a", "b"), all);
                } else {
                    assertEquals(Map.of("a", "1", "b", "2"), pairs(all));
                }
                assertEquals(List.of(integer(-1)), run(h, true, ttl("k")));
            }
        }
    }

    /** With nothing pending, a slice removes expired lists and hashes whole. */
    @Test
    void slicesRemoveExpiredCollections() {
        try (Harness h = new Harness()) {
            run(h, true, rpush("l", "a", "b"), pexpire("l", 50), hset("h", "f", "v"), pexpire("h", 50), rpush("stays", "x"));
            h.clock.advance(51);
            h.slices(3);
            assertNull(h.committedEntry("l"));
            assertNull(h.committedEntry("h"));
            assertEquals(1, h.committedSize());
            assertEquals(0, h.volatileCount());
        }
    }
}
