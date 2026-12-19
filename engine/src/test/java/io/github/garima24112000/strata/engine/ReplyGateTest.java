package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.ping;
import static io.github.garima24112000.strata.engine.Cmd.quit;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-003, section 4: one connection's replies leave in command order, and only after commit. */
class ReplyGateTest {

    @Test
    void setReplyWaitsForCommit() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("k", "v"));
            h.sync();
            assertEquals(List.of(), a.replies(), "a SET reply left before its write was committed");
            assertEquals(1, h.held(a));

            h.stage.releaseThrough(1);
            h.sync();
            assertEquals(List.of(Result.OK), a.results());
            assertEquals(1, a.replies().get(0).seq());
        }
    }

    @Test
    void pingWaitsBehindPendingSet() {
        try (Harness h = new Harness()) {
            h.commitInitial("other", "x", 1);
            Client a = h.client();
            Client b = h.client();
            a.send(set("k", "v2"), ping(), get("other"));
            b.send(ping());
            h.sync();
            assertEquals(List.of(), a.replies(), "a fast reply overtook a held one on the same connection");
            assertEquals(3, h.held(a));
            assertEquals(List.of(Result.PONG), b.results(), "another connection's PING must not wait");

            h.stage.releaseThrough(2);
            h.sync();
            assertEquals(List.of(Result.OK, Result.PONG, bulk("x")), a.results());
        }
    }

    @Test
    void quitIsReleasedInOrderAndClosesTheConnection() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(set("k", "v"), quit());
            h.sync();
            assertEquals(List.of(), a.replies());
            h.stage.releaseAll();
            h.sync();
            List<Reply> replies = a.replies();
            assertEquals(List.of(Result.OK, Result.OK), Cmd.results(replies));
            assertFalse(replies.get(0).closeConnection());
            assertTrue(replies.get(1).closeConnection());
        }
    }

    @Test
    void echoAndPingWithAMessageReturnTheMessage() {
        try (Harness h = new Harness()) {
            Client a = h.client();
            a.send(Cmd.echo("hello"), new Command.Ping(Cmd.bytes("there")));
            h.sync();
            assertEquals(List.of(bulk("hello"), bulk("there")), a.results());
        }
    }
}
