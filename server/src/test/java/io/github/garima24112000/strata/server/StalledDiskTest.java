package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.LogInfo;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.LogOnTestDisk;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The server at {@code everysec} on a disk that stops syncing, with the production limits (ADR-004, section 6): what clients
 * see. The disk is held by the test and the log's time is moved by it. The limits themselves: {@code EverysecLimitTest}.
 */
class StalledDiskTest {
    private static final String OK = "+OK\r\n";
    private static final long B = 32L << 20;

    private final RecordingLog lines = new RecordingLog();
    private final List<Throwable> fatals = new ArrayList<>();
    private LogOnTestDisk log;
    private StrataServer server;

    @BeforeEach
    void start() throws IOException {
        log = LogOnTestDisk.createWithOneFile(LogLevel.EVERYSEC);
        server = StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()), log.log.stage(),
                log.log.state(), StrataServer.executorSettings(lines), lines, fatals::add, ReplyObserver.NONE);
    }

    @AfterEach
    void stop() {
        log.release();
        server.close();
        assertEquals(List.of(), fatals);
    }

    /** Reads of committed data, each answered while the disk stands still. */
    private static void readsAreAnswered(RespClient reader) throws IOException {
        for (int i = 0; i < 200; i++) {
            reader.send(new String[] {"GET", "a"}, new String[] {"PING"}, new String[] {"EXISTS", "a", "b"});
            assertEquals(List.of("$1\r\n1\r\n", "+PONG\r\n", ":2\r\n"), reader.readTexts(3));
        }
    }

    private static boolean hasReply(RespClient c) {
        try {
            return c.available() > 0;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertInfo(RespClient c, String... fields) throws IOException {
        c.send("INFO", "persistence");
        String info = c.readText();
        for (String field : fields) {
            assertTrue(info.contains("\r\n" + field + "\r\n"), field + " in " + info);
        }
    }

    @Test
    void writesStopAtTStopAndReadsGoOn() throws Exception {
        try (RespClient writer = new RespClient(server.address()); RespClient late = new RespClient(server.address());
                RespClient reader = new RespClient(server.address())) {
            writer.send("SET", "a", "1");
            assertEquals(OK, writer.readText());
            log.hold();
            log.advance(Duration.ofSeconds(1));
            log.awaitHeld();
            writer.send("SET", "b", "1");
            assertEquals(OK, writer.readText(), "a sync that does not return holds up nobody yet");
            assertInfo(reader, "log_stalled:0", "oldest_unsynced_ms:1000", "durable_seq:0");

            log.advance(Duration.ofSeconds(1)); // T_warn
            TestServer.await("the warning", () -> log.warnings.size() == 1);
            assertInfo(reader, "log_stalled:1", "oldest_unsynced_ms:2000");
            writer.send("SET", "b", "2");
            assertEquals(OK, writer.readText(), "a warning stops nothing");
            readsAreAnswered(reader);

            log.advance(Duration.ofSeconds(8)); // T_stop
            late.send("SET", "c", "1");
            TestServer.await("the gate closes, or the write is answered", () -> log.isGateClosed() || hasReply(late));
            writer.send("GET", "c");
            readsAreAnswered(reader);
            assertInfo(reader, "oldest_unsynced_ms:10000", "pending_writes:1", "commit_point:3", "read_only:0");
            assertEquals(0, late.available() + writer.available(), "neither the write nor the read of its value is answered");

            log.advance(Duration.ofSeconds(4));
            readsAreAnswered(reader);
            log.release();
            assertEquals(OK, late.readText());
            assertEquals("$1\r\n1\r\n", writer.readText());
            assertInfo(reader, "max_oldest_unsynced_ms:14000", "pending_writes:0");
            TestServer.await("the last line", () -> log.warnings.getLast().contains("has caught up"));
            assertEquals(3, log.warnings.size(), "at 2 s, again 10 s later, and at the end: " + log.warnings);
            assertTrue(log.warnings.getLast().contains("the longest wait was 14000 ms"), log.warnings.toString());
        }
    }

    /** With the production value of B, by clients that write as fast as they are answered. */
    @Test
    void acknowledgedBytesStopAtTheLimitAndReadsGoOn() throws Exception {
        String value = "v".repeat(1 << 20);
        int acknowledged = 0;
        try (RespClient writer = new RespClient(server.address()); RespClient reader = new RespClient(server.address())) {
            writer.send("MSET", "a", "1", "b", "1");
            assertEquals(OK, writer.readText());
            log.hold();
            while (acknowledged < 40) {
                writer.send("SET", "big", value);
                TestServer.await("an answer, or the gate closes", () -> hasReply(writer) || log.isGateClosed());
                if (writer.available() == 0) {
                    break;
                }
                assertEquals(OK, writer.readText());
                acknowledged++;
            }
            LogInfo info = log.info();
            assertEquals(31, acknowledged, info.toString());
            assertTrue(info.unsyncedBytes() <= B && info.unsyncedBytes() > B - (2L << 20), info.toString());
            assertEquals(0, info.durableSeq());
            readsAreAnswered(reader);
            assertInfo(reader, "pending_writes:1", "unsynced_bytes:" + info.unsyncedBytes());
            log.release();
            assertEquals(OK, writer.readText());
            assertTrue(log.info().maxUnsyncedBytes() <= B, log.info().toString());
        }
    }
}
