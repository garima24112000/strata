package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.LogOnTestDisk;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Stopping the server while its disk does not answer (ADR-004, section 6): what clients are told, what is on the disk, and what
 * the next start finds, after the process has ended and after a power failure.
 */
class StalledShutdownTest {
    private static final String OK = "+OK\r\n";

    private final RecordingLog lines = new RecordingLog();
    private final List<Throwable> fatals = new ArrayList<>();

    private StrataServer start(LogOnTestDisk log) throws IOException {
        return StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()), log.log.stage(),
                log.log.state(), StrataServer.executorSettings(lines), lines, fatals::add, ReplyObserver.NONE);
    }

    private static String value(String v) {
        return "$" + v.length() + "\r\n" + v + "\r\n";
    }

    private static String uncertain(long f, boolean write) {
        return "-UNCERTAIN persistence failed at seq " + f + "; "
                + (write ? "the outcome of this write is unknown" : "this reply depended on a write at or after it") + "\r\n";
    }

    /** {@code k} is 1 and synced; then the disk stops, and {@code k} is set to 2 and read by another client. Planted W23. */
    @ParameterizedTest
    @CsvSource({"ALWAYS, false", "ALWAYS, true", "EVERYSEC, false", "EVERYSEC, true"})
    void waitingClientsAreToldAndTheNextStartIsRight(LogLevel level, boolean writesHangToo) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.createWithOneFile(level, Duration.ofMillis(500));
        boolean acknowledged = level == LogLevel.EVERYSEC && !writesHangToo;
        StrataServer server = start(log);
        try (RespClient writer = new RespClient(server.address()); RespClient reader = new RespClient(server.address());
                RespClient idle = new RespClient(server.address())) {
            writer.send("SET", "k", "1");
            assertEquals(OK, writer.readText());
            log.advance(Duration.ofSeconds(1));
            TestServer.await("the first write is synced", () -> log.info().durableSeq() == 1);
            idle.send("GET", "k");
            assertEquals(value("1"), idle.readText());

            if (writesHangToo) {
                log.holdWrites();
            } else {
                log.hold();
            }
            writer.send("SET", "k", "2");
            if (acknowledged) {
                assertEquals(OK, writer.readText());
                log.advance(Duration.ofSeconds(1));
            }
            log.awaitHeld();
            reader.send("GET", "k");
            TestServer.await("the read is executed", () -> server.connections().stream().mapToLong(c -> c.executed.get()).sum() == 4);

            server.close();

            if (acknowledged) {
                assertEquals(value("2"), reader.readText());
            } else {
                assertEquals(uncertain(2, true), writer.readText(), "told, not left with a closed connection");
                assertEquals(uncertain(2, false), reader.readText());
            }
            for (RespClient c : List.of(writer, reader, idle)) {
                assertTrue(c.atEnd(), "nothing more, then the connection closes");
            }
        }
        assertEquals(List.of(), fatals, "a slow disk is not a bug");
        assertFalse(lines.lines().stream().anyMatch(l -> l.startsWith("ERROR")), lines.lines().toString());
        assertTrue(log.warnings.getLast().contains("did not answer within 500 ms while the server was stopping"), log.warnings.toString());
        assertEquals(acknowledged, log.warnings.getLast().contains("the acknowledged writes from seq 2 to 2 are written but not known"),
                log.warnings.toString());

        // Written and not synced: there after the end of the process, gone after a power failure. Not written: gone after both.
        checkNextStart(log, false, writesHangToo ? "1" : "2");
        checkNextStart(log, true, "1");
        log.release();
    }

    private void checkNextStart(LogOnTestDisk log, boolean powerFailure, String expected) throws Exception {
        LogOnTestDisk next = log.restart(powerFailure);
        StrataServer server = start(next);
        try (RespClient c = new RespClient(server.address())) {
            c.send(new String[] {"GET", "k"}, new String[] {"DBSIZE"}, new String[] {"SET", "k", "3"});
            assertEquals(List.of(value(expected), ":1\r\n", OK), c.readTexts(3), "power failure: " + powerFailure);
        } finally {
            server.close();
        }
        LogOnTestDisk last = next.restart(true);
        StrataServer again = start(last);
        try (RespClient c = new RespClient(again.address())) {
            c.send("GET", "k");
            assertEquals(value("3"), c.readText(), "the server that started after the stall works, and a normal stop syncs everything");
        } finally {
            again.close();
        }
        assertEquals(List.of(), fatals);
    }

    /** The disk answers again while the server is stopping: as any other stop, nothing is lost. */
    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void aDiskThatRecoversInTimeLosesNothing(LogLevel level) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.createWithOneFile(level);
        StrataServer server = start(log);
        InetSocketAddress address = server.address();
        try (RespClient writer = new RespClient(address)) {
            log.holdWrites();
            writer.send("SET", "k", "1");
            log.awaitHeld();
            Thread stop = Thread.ofPlatform().start(server::close);
            TestServer.await("the server accepts no connection", () -> refused(address));
            assertEquals(0, writer.available());
            log.release();
            assertEquals(OK, writer.readText());
            assertTrue(writer.atEnd());
            assertTrue(stop.join(TestServer.LIMIT));
        }
        assertEquals(List.of(), fatals);
        assertFalse(lines.lines().stream().anyMatch(l -> l.startsWith("ERROR")), lines.lines().toString());
        checkNextStart(log, true, "1");
    }

    private static boolean refused(InetSocketAddress address) {
        try {
            new RespClient(address).close();
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** What the log reports when it gives up must still reach the clients. */
    @Test
    void theLogGivesUpBeforeTheWholeShutdownDoes() {
        Duration left = ServerConfig.defaults().shutdownTimeout().minus(LogOnTestDisk.productionCloseLimit());
        assertTrue(left.compareTo(Duration.ofSeconds(2)) >= 0, left.toString());
    }
}
