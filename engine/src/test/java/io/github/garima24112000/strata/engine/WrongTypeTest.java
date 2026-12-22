package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.array;
import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.expire;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.hdel;
import static io.github.garima24112000.strata.engine.Cmd.hget;
import static io.github.garima24112000.strata.engine.Cmd.hgetall;
import static io.github.garima24112000.strata.engine.Cmd.hlen;
import static io.github.garima24112000.strata.engine.Cmd.hset;
import static io.github.garima24112000.strata.engine.Cmd.incr;
import static io.github.garima24112000.strata.engine.Cmd.incrby;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static io.github.garima24112000.strata.engine.Cmd.decr;
import static io.github.garima24112000.strata.engine.Cmd.llen;
import static io.github.garima24112000.strata.engine.Cmd.lpop;
import static io.github.garima24112000.strata.engine.Cmd.lpush;
import static io.github.garima24112000.strata.engine.Cmd.lrange;
import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.rpop;
import static io.github.garima24112000.strata.engine.Cmd.rpush;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static io.github.garima24112000.strata.engine.Cmd.setEx;
import static io.github.garima24112000.strata.engine.Cmd.uncertainDependent;
import static io.github.garima24112000.strata.engine.Cmd.uncertainWrite;
import static io.github.garima24112000.strata.engine.Cmd.wrongType;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-010, section 5 and G-2: every command against a key of another type, committed and pending. */
class WrongTypeTest {

    private static final Map<String, Command> STRING_COMMANDS = new LinkedHashMap<>();
    private static final Map<String, Command> LIST_COMMANDS = new LinkedHashMap<>();
    private static final Map<String, Command> HASH_COMMANDS = new LinkedHashMap<>();

    static {
        STRING_COMMANDS.put("GET", get("k"));
        STRING_COMMANDS.put("INCR", incr("k"));
        STRING_COMMANDS.put("DECR", decr("k"));
        STRING_COMMANDS.put("INCRBY", incrby("k", 5));
        LIST_COMMANDS.put("LPUSH", lpush("k", "x"));
        LIST_COMMANDS.put("RPUSH", rpush("k", "x"));
        LIST_COMMANDS.put("LPOP", lpop("k"));
        LIST_COMMANDS.put("RPOP", rpop("k"));
        LIST_COMMANDS.put("LPOP count", lpop("k", 2));
        LIST_COMMANDS.put("RPOP count 0", rpop("k", 0));
        LIST_COMMANDS.put("LRANGE", lrange("k", 0, -1));
        LIST_COMMANDS.put("LLEN", llen("k"));
        HASH_COMMANDS.put("HSET", hset("k", "f", "x"));
        HASH_COMMANDS.put("HGET", hget("k", "f"));
        HASH_COMMANDS.put("HDEL", hdel("k", "f"));
        HASH_COMMANDS.put("HGETALL", hgetall("k"));
        HASH_COMMANDS.put("HLEN", hlen("k"));
    }

    private static void check(Command holder, Map<String, Command> others, boolean pending) {
        others.forEach((name, command) -> {
            try (Harness h = new Harness()) {
                h.client().send(holder);
                h.sync();
                if (!pending) {
                    h.stage.releaseAll();
                }
                Client c = h.client();
                c.send(command);
                h.sync();
                assertEquals(pending ? List.of() : List.of(wrongType()), c.results(), name + (pending ? " waits" : ""));
                h.stage.releaseAll();
                h.sync();
                assertEquals(List.of(wrongType()), c.results(), name);
                assertEquals(1, h.lastAssigned(), name + " changed nothing and got no seq");
            }
        });
    }

    @Test
    void everyCommandRejectsEveryOtherType() {
        for (boolean pending : new boolean[] {false, true}) {
            check(rpush("k", "a", "b"), STRING_COMMANDS, pending);
            check(rpush("k", "a", "b"), HASH_COMMANDS, pending);
            check(set("k", "v"), LIST_COMMANDS, pending);
            check(set("k", "v"), HASH_COMMANDS, pending);
            check(hset("k", "f", "v"), STRING_COMMANDS, pending);
            check(hset("k", "f", "v"), LIST_COMMANDS, pending);
        }
    }

    /** Timeline (d) (planted T7): the error is a fact about the pending list, so it waits, and fails with it. */
    @Test
    void errorAgainstAPendingValueDependsOnIt() {
        for (boolean fail : new boolean[] {false, true}) {
            try (Harness h = new Harness()) {
                h.commitInitial("k", "v", 1);
                Client a = h.client();
                Client b = h.client();
                a.send(del("k"), rpush("k", "x"));
                b.send(get("k"), incr("k"));
                h.sync();
                assertEquals(List.of(), b.results(), "the error left before the list it is about was committed");
                if (fail) {
                    h.stage.failNow();
                    b.send(get("k"));
                    h.sync();
                    assertEquals(List.of(uncertainWrite(2), uncertainWrite(2)), a.results());
                    assertEquals(List.of(uncertainDependent(2), uncertainDependent(2), bulk("v")), b.results());
                } else {
                    h.stage.releaseAll();
                    h.sync();
                    assertEquals(List.of(integer(1), integer(1)), a.results());
                    assertEquals(List.of(wrongType(), wrongType()), b.results());
                }
            }
        }
    }

    /** Planted T19. A pending list still makes the whole reply wait. */
    @Test
    void mgetGivesNilForOtherTypes() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(set("s", "v"), rpush("l", "a"), hset("h", "f", "v"), mget("s", "l", "h", "absent", "s"));
            h.sync();
            h.stage.releaseThrough(1);
            h.sync();
            assertEquals(List.of(Result.OK), c.results());
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(Result.OK, integer(1), integer(1), array("v", null, null, null, "v")), c.results());
        }
    }

    /** An expired value has no type: every command sees an absent key. */
    @Test
    void anExpiredValueOfAnotherTypeIsAbsent() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            c.send(setEx("k", "v", 1), rpush("l", "a"), expire("l", 1), hset("h", "f", "v"), expire("h", 1));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            h.clock.advance(1_001);
            c.send(rpush("k", "x"), incr("l"), rpush("h", "x"), hset("k2", "f", "v"));
            h.sync();
            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of(integer(1), integer(1), integer(1), integer(1)), c.results().subList(5, 9));
        }
    }
}
