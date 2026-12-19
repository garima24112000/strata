package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each way a connection ends (ADR-002, section 6), over real sockets. */
class ConnectionEndTest {

    @Test
    void clientClosingWithRepliesPendingReturnsEveryCredit() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.send(new String[] {"SET", "a", "1"}, new String[] {"SET", "b", "2"}, new String[] {"GET", "a"});
            TestServer.await("three commands executed", () -> t.executed() == 3);
            // A reset, not a plain close: after a plain close the server sees only end of input and
            // keeps the connection open for the replies (next test).
            c.socket.setSoLinger(true, 0);
            c.close();
            TestServer.await("the server saw the close", () -> t.openConnections() == 0);
            assertEquals(1, t.server.connections().size(), "still registered: two writes are pending");

            t.stage.releaseAll();

            assertTrue(t.server.awaitIdle(TestServer.LIMIT),
                    "the released replies are discarded and every credit returns: " + t.server.creditSnapshot());
            assertEquals(2, (int) t.view(v -> v.committed().size()), "admitted writes still commit");
        }
    }

    @Test
    void nothingAfterQuitIsExecuted() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.send(new String[] {"SET", "a", "1"}, new String[] {"QUIT"}, new String[] {"SET", "b", "2"});
            assertEquals(List.of("+OK\r\n", "+OK\r\n"), c.readTexts(2));
            assertTrue(c.atEnd());
            assertEquals(1L, (long) t.view(v -> v.lastAssigned()), "the SET after QUIT never ran");
        }
    }

    @Test
    void protocolErrorReplyComesAfterPendingSet() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.sendRaw(new String(RespClient.command("SET", "k", "v"), java.nio.charset.StandardCharsets.ISO_8859_1) + "*1\r\n$-1\r\n");
            TestServer.await("the SET and the error command executed", () -> t.executed() == 2);
            t.view(v -> v.lastAssigned()); // the executor has released whatever it could
            assertEquals(0, c.available(), "the error waits behind the held +OK");
            t.stage.releaseAll();
            assertEquals(List.of("+OK\r\n", "-ERR Protocol error: invalid bulk length\r\n"), c.readTexts(2));
            assertTrue(c.atEnd());
        }
    }

    @Test
    void protocolErrorAtTheConnectionLimitIsAdmittedAndCounted() throws Exception {
        ServerConfig config = ServerConfig.defaults().withMaxUnansweredCommands(1);
        try (TestServer t = new TestServer(config, ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.sendRaw(new String(RespClient.command("SET", "k", "v"), java.nio.charset.StandardCharsets.ISO_8859_1) + "*1\r\n$-1\r\n");
            TestServer.await("the error command executed beyond the limit", () -> t.executed() == 2);
            assertEquals(2, t.server.connections().get(0).credits.snapshot().commands(), "it counts like any command");
            t.stage.releaseAll();
            assertEquals("+OK\r\n", c.readText());
            assertTrue(c.readText().startsWith("-ERR Protocol error: "));
            assertTrue(c.atEnd());
        }
    }

    @Test
    void connectionsBeyondTheLimitAreRefused() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults().withMaxConnections(1), ControllableCommitStage.running())) {
            RespClient first = t.client();
            first.send("PING");
            assertEquals("+PONG\r\n", first.readText());
            RespClient second = t.client();
            assertEquals("-ERR max number of clients reached\r\n", second.readText());
            assertTrue(second.atEnd());
            first.send("PING");
            assertEquals("+PONG\r\n", first.readText());
        }
    }

    @Test
    void clientClosingPlainlyWithRepliesPendingReturnsEveryCreditOnceTheyAreWritten() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.send(new String[] {"SET", "a", "1"}, new String[] {"SET", "b", "2"}, new String[] {"GET", "a"});
            TestServer.await("three commands executed", () -> t.executed() == 3);
            c.close();
            Connection conn = t.onlyConnection();
            TestServer.await("the server saw end of input", conn::inputEnded);
            assertEquals(1, t.openConnections(), "open until its replies are written");
            t.stage.releaseAll();
            assertTrue(t.server.awaitIdle(TestServer.LIMIT),
                    "the replies are written (or fail) and every credit returns: " + t.server.creditSnapshot());
            assertEquals(2, (int) t.view(v -> v.committed().size()), "admitted writes still commit");
        }
    }

    @Test
    void halfCloseStillGetsEveryReplyThenTheConnectionCloses() throws Exception {
        try (TestServer t = new TestServer()) {
            for (int i = 0; i < 200; i++) {
                RespClient c = t.client();
                c.send(new String[] {"SET", "k" + i, "v" + i}, new String[] {"GET", "k" + i});
                c.socket.shutdownOutput(); // end of input: no more commands
                assertEquals(List.of("+OK\r\n", "$" + ("v" + i).length() + "\r\nv" + i + "\r\n"), c.readTexts(2), "round " + i);
                assertTrue(c.atEnd(), "then the server closes");
            }
        }
    }

    @Test
    void halfCloseWaitsForHeldRepliesAndDropsAPartialCommand() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            RespClient c = t.client();
            c.sendRaw(new String(RespClient.command("SET", "k", "v"), java.nio.charset.StandardCharsets.ISO_8859_1) + "*2\r\n$3\r\nGE");
            assertTrue(t.stage.awaitSubmitted(1, TestServer.LIMIT));
            c.socket.shutdownOutput();
            Connection conn = t.onlyConnection();
            TestServer.await("the server saw end of input", conn::inputEnded);
            t.stage.releaseAll();
            assertEquals("+OK\r\n", c.readText(), "the held reply is still written after end of input");
            assertTrue(c.atEnd(), "the partial command is dropped and the connection closes");
            assertEquals(1L, (long) t.view(v -> v.lastAssigned()));
        }
    }

    @Test
    void halfCloseThenAResetEndsCleanlyWithEveryCreditBack() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient setup = t.client();
            setup.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[1 << 20]));
            assertEquals("+OK\r\n", setup.readText());
            RespClient c = t.client();
            byte[] get = RespClient.command("GET", "big");
            // 10 MiB of replies: below the output limit, so the reader still sees end of input.
            byte[] many = new byte[get.length * 10];
            for (int i = 0; i < 10; i++) {
                System.arraycopy(get, 0, many, i * get.length, get.length);
            }
            c.sendRaw(many);
            c.socket.shutdownOutput();
            TestServer.await("the server saw end of input", () -> t.server.connections().stream().anyMatch(Connection::inputEnded));
            c.socket.setSoLinger(true, 0);
            c.socket.close(); // reset: the writer gets a write error with replies still to write
            TestServer.await("the connection ended", () -> t.server.connections().size() == 1);
            assertTrue(t.log.contains("write error"), "ended by the write error");
        }
    }
}
