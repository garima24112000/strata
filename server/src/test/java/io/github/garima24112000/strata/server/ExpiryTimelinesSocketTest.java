package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 2 (a) over sockets, both layers: a pending value that expires before its commit
 * gives a nil that waits for the commit, and an error if the commit fails. The executor's clock is
 * frozen and moved by the test; the stage is paused.
 */
class ExpiryTimelinesSocketTest {

    private static TestServer start() throws Exception {
        TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused());
        t.clock.freeze();
        RespClient setup = t.client();
        setup.send("SET", "k", "v1");
        // Released only once submitted: releaseAll() covers what the stage holds, nothing later.
        TestServer.await("the setup SET submitted", () -> t.stage.submittedSeqs().size() == 1);
        t.stage.releaseAll();
        assertEquals("+OK\r\n", setup.readText());
        return t;
    }

    @Test
    void aNilFromAnExpiredPendingWriteWaitsForItsCommit() throws Exception {
        try (TestServer t = start()) {
            RespClient a = t.client();
            RespClient b = t.client();
            a.send("SET", "k", "v2", "PX", "10"); // seq 2
            TestServer.await("seq 2 executed", () -> t.view(v -> v.lastAssigned()) == 2L);
            t.clock.advance(20);
            b.send("GET", "k");
            TestServer.await("B's GET executed", () -> t.executed() == 3);
            assertEquals(0, b.available(), "the nil waits for seq 2");
            t.stage.releaseAll();
            assertEquals("+OK\r\n", a.readText());
            assertEquals("$-1\r\n", b.readText());
        }
    }

    @Test
    void ifTheCommitFailsTheNilIsNeverSent() throws Exception {
        try (TestServer t = start()) {
            RespClient a = t.client();
            RespClient b = t.client();
            a.send("SET", "k", "v2", "PX", "10");
            TestServer.await("seq 2 executed", () -> t.view(v -> v.lastAssigned()) == 2L);
            t.clock.advance(20);
            b.send("GET", "k");
            TestServer.await("B's GET executed", () -> t.executed() == 3);
            assertEquals(0, b.available(), "the nil waits for seq 2");
            t.stage.failNow();
            assertEquals("-UNCERTAIN persistence failed at seq 2; the outcome of this write is unknown\r\n", a.readText());
            assertEquals("-UNCERTAIN persistence failed at seq 2; this reply depended on a write at or after it\r\n", b.readText());
            b.send("GET", "k");
            assertEquals("$2\r\nv1\r\n", b.readText());
            assertEquals(List.of(), t.fatals);
        }
    }
}
