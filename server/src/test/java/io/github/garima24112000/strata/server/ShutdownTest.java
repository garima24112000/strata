package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Server shutdown (ADR-002, section 6), over real sockets. */
class ShutdownTest {

    @Test
    void everyAdmittedWriteIsAnsweredWhenCommitsAreDelayed() throws Exception {
        ControllableCommitStage stage = ControllableCommitStage.running();
        stage.delay(Duration.ofMillis(1));
        try (TestServer t = new TestServer(ServerConfig.defaults(), stage)) {
            RespClient c = t.client();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (int i = 0; i < 4_000; i++) {
                all.write(RespClient.command("SET", "k" + i, "v" + i));
            }
            c.sendRaw(all.toByteArray());
            assertTrue(stage.awaitSubmitted(4_000, TestServer.LIMIT), "all admitted");

            t.server.close();

            for (int i = 0; i < 4_000; i++) {
                assertEquals("+OK\r\n", c.readText(), "reply " + i);
            }
            assertTrue(c.atEnd(), "then the connection closes");
            assertEquals(4_000, stage.highestReported());
        }
    }

    @Test
    void aReaderBlockedInReadIsWoken() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.send("PING");
            assertEquals("+PONG\r\n", c.readText()); // the reader is now blocked in read
            long start = System.nanoTime();
            t.server.close();
            assertTrue(System.nanoTime() - start < TestServer.LIMIT.toNanos());
            assertTrue(c.atEnd());
        }
    }

    @Test
    void aReaderWaitingForPendingWriteCreditIsWokenAndItsCommandNeverRuns() throws Exception {
        ServerConfig config = ServerConfig.defaults().withPendingWriteBytes(100);
        try (TestServer t = new TestServer(config, ControllableCommitStage.paused())) {
            String value = "x".repeat(60);
            RespClient first = t.client();
            first.send("SET", "a", value);
            assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
            RespClient second = t.client();
            second.send("SET", "b", value);
            TestServer.await("the second writer waits for credit", () -> t.server.creditSnapshot().pendingWriteWaiters() == 1);

            t.server.close();

            assertEquals(List.of(1L), t.stage.submittedSeqs(), "the waiting write was never executed");
            assertEquals("-UNCERTAIN persistence failed at seq 1; the outcome of this write is unknown\r\n", first.readText(),
                    "the paused stage fails what it holds when it is closed, before the executor stops");
            assertTrue(first.atEnd());
            assertTrue(second.atEnd(), "no reply for a command that was never admitted");
        }
    }
}
