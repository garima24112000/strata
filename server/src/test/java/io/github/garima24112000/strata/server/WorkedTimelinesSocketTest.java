package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-003, section 10, over real sockets. Start: committed k = v1 with C = L = 10. Client A sends
 * {@code SET k v2} and {@code GET k} in one packet; client B's {@code GET k} reaches the executor
 * after both.
 */
class WorkedTimelinesSocketTest {
    private static final String UNCERTAIN_WRITE = "-UNCERTAIN persistence failed at seq 11; the outcome of this write is unknown\r\n";
    private static final String UNCERTAIN_DEPENDENT = "-UNCERTAIN persistence failed at seq 11; this reply depended on a write at or after it\r\n";

    private static RespClient[] start(TestServer t) throws Exception {
        RespClient setup = t.client();
        for (int i = 1; i < 10; i++) {
            setup.send("SET", "k", "filler" + i);
        }
        setup.send("SET", "k", "v1");
        TestServer.await("setup executed", () -> t.executed() == 10);
        t.stage.releaseAll();
        assertEquals(10, setup.readTexts(10).size());
        assertEquals(10L, (long) t.view(v -> v.commitPoint()));

        RespClient a = t.client();
        RespClient b = t.client();
        a.send(new String[] {"SET", "k", "v2"}, new String[] {"GET", "k"}); // step 1
        TestServer.await("A's two commands executed (steps 3, 4)", () -> t.executed() == 12);
        b.send("GET", "k"); // steps 2 and 5
        TestServer.await("B's GET executed (step 5)", () -> t.executed() == 13);
        assertEquals(11L, (long) t.view(v -> v.lastAssigned()));
        assertEquals(0, a.available(), "A's replies are held");
        assertEquals(0, b.available(), "B's GET is held: it read the pending v2");
        return new RespClient[] {a, b};
    }

    @Test
    void timelineA_theCommitSucceeds() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient[] ab = start(t);
            t.stage.releaseThrough(11); // steps 6 to 8
            assertEquals(List.of("+OK\r\n", "$2\r\nv2\r\n"), ab[0].readTexts(2));
            assertEquals("$2\r\nv2\r\n", ab[1].readText());
        }
    }

    @Test
    void timelineB_theCommitFails() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient[] ab = start(t);
            RespClient a = ab[0];
            RespClient b = ab[1];
            t.stage.failNow(); // steps 6 and 7: fails from 11, the lowest seq not committed
            assertEquals(List.of(UNCERTAIN_WRITE, UNCERTAIN_DEPENDENT), a.readTexts(2)); // step 8
            assertEquals(UNCERTAIN_DEPENDENT, b.readText());
            b.send("GET", "k"); // step 9
            assertEquals("$2\r\nv1\r\n", b.readText());
            a.send("SET", "k", "v3"); // step 10
            assertEquals("-READONLY persistence failed at seq 11; no writes are accepted until restart\r\n", a.readText());
        }
    }
}
