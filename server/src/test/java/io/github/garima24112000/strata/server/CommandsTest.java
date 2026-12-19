package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The seven commands over a real socket, and their errors (ADR-003, work split for step 2.3). */
class CommandsTest {

    @Test
    void pingEchoAndQuit() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.send(new String[] {"PING"}, new String[] {"ping", "hello"}, new String[] {"EcHo", "a b"}, new String[] {"QUIT"});
            assertEquals(List.of("+PONG\r\n", "$5\r\nhello\r\n", "$3\r\na b\r\n", "+OK\r\n"), c.readTexts(4));
            assertTrue(c.atEnd(), "QUIT closes the connection after +OK");
        }
    }

    @Test
    void setGetDelExistsAnyCase() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.send(new String[] {"set", "k", "v1"}, new String[] {"GET", "k"}, new String[] {"Get", "missing"},
                    new String[] {"exists", "k", "k", "missing"}, new String[] {"DEL", "k", "k", "missing"},
                    new String[] {"GET", "k"}, new String[] {"DEL", "k"});
            assertEquals(List.of("+OK\r\n", "$2\r\nv1\r\n", "$-1\r\n", ":2\r\n", ":1\r\n", "$-1\r\n", ":0\r\n"), c.readTexts(7));
        }
    }

    @Test
    void inlineCommandsWork() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.sendRaw("SET k hello\r\nGET k\r\nping\n");
            assertEquals(List.of("+OK\r\n", "$5\r\nhello\r\n", "+PONG\r\n"), c.readTexts(3));
        }
    }

    @Test
    void errorsAreClearAndTheConnectionStaysUsable() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.send(new String[] {"GET"}, new String[] {"PING", "a", "b"}, new String[] {"SET", "k"},
                    new String[] {"SET", "k", "v", "EX", "10"}, new String[] {"SET", "k", "v", "bogus"},
                    new String[] {"FLUSHALL", "x"}, new String[] {"DEL"}, new String[] {"EXISTS"}, new String[] {"ECHO"},
                    new String[] {"PING"});
            assertEquals(List.of(
                    "-ERR wrong number of arguments for 'get' command\r\n",
                    "-ERR wrong number of arguments for 'ping' command\r\n",
                    "-ERR wrong number of arguments for 'set' command\r\n",
                    "-ERR SET option EX is not supported yet; only SET key value is\r\n",
                    "-ERR syntax error\r\n",
                    "-ERR unknown command 'FLUSHALL', with args beginning with: 'x' \r\n",
                    "-ERR wrong number of arguments for 'del' command\r\n",
                    "-ERR wrong number of arguments for 'exists' command\r\n",
                    "-ERR wrong number of arguments for 'echo' command\r\n",
                    "+PONG\r\n"), c.readTexts(10));
            assertEquals(0L, (long) t.view(v -> v.lastAssigned()), "no error wrote anything");
        }
    }

    @Test
    void clientBytesInAnErrorAreEscaped() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.sendRaw(RespClient.command("BAD\r\nCMD".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), new byte[] {(byte) 0xff, '\''}));
            assertEquals("-ERR unknown command 'BAD\\x0d\\x0aCMD', with args beginning with: '\\xff\\x27' \r\n", c.readText());
        }
    }

    /** The unknown-command error's form, as redis-server 8.12.2 gives it (scripts/compat.sh). */
    @Test
    void unknownCommandErrorListsArgumentsLikeRedis() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            String[] twelve = {"FOO", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12"};
            String[] many = new String[40];
            many[0] = "FOO";
            for (int i = 1; i < many.length; i++) {
                many[i] = "arg" + i;
            }
            c.send(new String[] {"FOO"}, new String[] {""}, twelve, many);
            StringBuilder expectedMany = new StringBuilder();
            for (int i = 1; expectedMany.length() < 128; i++) {
                expectedMany.append("'arg").append(i).append("' ");
            }
            assertEquals(List.of(
                    "-ERR unknown command 'FOO'\r\n",
                    "-ERR unknown command ''\r\n",
                    "-ERR unknown command 'FOO', with args beginning with: '1' '2' '3' '4' '5' '6' '7' '8' '9' '10' '11' '12' \r\n",
                    "-ERR unknown command 'FOO', with args beginning with: " + expectedMany + "\r\n"), c.readTexts(4));
        }
    }

    @Test
    void binaryValuesRoundTrip() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            byte[] value = new byte[100_000];
            for (int i = 0; i < value.length; i++) {
                value[i] = (byte) i;
            }
            c.sendRaw(RespClient.command("SET".getBytes(), new byte[] {0, '\r', '\n'}, value));
            c.sendRaw(RespClient.command("GET".getBytes(), new byte[] {0, '\r', '\n'}));
            assertEquals("+OK\r\n", c.readText());
            assertEquals(io.github.garima24112000.strata.protocol.BulkString.of(value), c.read());
        }
    }

    @Test
    void protocolErrorRepliesThenCloses() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            c.sendRaw("*1\r\n$-1\r\n");
            assertEquals("-ERR Protocol error: invalid bulk length\r\n", c.readText());
            assertTrue(c.atEnd());
        }
    }
}
