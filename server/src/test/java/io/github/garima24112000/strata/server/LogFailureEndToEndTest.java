package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.LogOnTestDisk;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * B2's checks with the real log under a real server (ADR-004, section 11): its {@code write} or {@code force} fails at F.
 * From F on every write gets an error, no client ever sees the value, and the server is read-only until a restart.
 */
class LogFailureEndToEndTest {
    private static final String OK = "+OK\r\n";
    private static final String OLD = "$3\r\nold\r\n";

    private static StrataServer start(LogOnTestDisk log, List<Throwable> fatals) throws IOException {
        RecordingLog lines = new RecordingLog();
        return StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()), log.log.stage(),
                log.log.state(), StrataServer.executorSettings(lines), lines, fatals::add, ReplyObserver.NONE);
    }

    private static String uncertain(long f, boolean write) {
        return "-UNCERTAIN persistence failed at seq " + f + "; "
                + (write ? "the outcome of this write is unknown" : "this reply depended on a write at or after it") + "\r\n";
    }

    /** Waits until the server has executed {@code n} commands. */
    private static void awaitExecuted(StrataServer server, long n) {
        TestServer.await(n + " commands executed",
                () -> server.connections().stream().mapToLong(c -> c.executed.get()).sum() == n);
    }

    @Test
    void aFailedSync() throws Exception {
        check(false);
    }

    @Test
    void aFailedWrite() throws Exception {
        check(true);
    }

    private static void check(boolean failTheWrite) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.create();
        List<Throwable> fatals = new ArrayList<>();
        StrataServer server = start(log, fatals);
        long f = 3;
        try (RespClient a = new RespClient(server.address()); RespClient b = new RespClient(server.address());
                RespClient first = new RespClient(server.address())) {
            a.send("SET", "k", "old");
            assertEquals(OK, a.readText());
            log.hold();
            // Keeps the log busy with a sync, so that everything below is executed and becomes one batch, which then fails.
            first.send("SET", "other", "x");
            log.awaitHeld();
            int before = 2;
            a.send(new String[] {"SET", "k", "new"}, new String[] {"GET", "k"}, new String[] {"MSET", "k", "newer", "m", "1"});
            awaitExecuted(server, before + 3);
            b.send("GET", "k");
            awaitExecuted(server, before + 4);
            if (failTheWrite) {
                log.failNextWrite();
            } else {
                log.failSecondSync();
            }
            assertEquals(0, a.available() + b.available(), "nobody was told anything yet");
            log.release();

            assertEquals(OK, first.readText(), "the batch before the failed one is committed");
            assertEquals(List.of(uncertain(f, true), uncertain(f, false), uncertain(f, true)), a.readTexts(3));
            assertEquals(uncertain(f, false), b.readText());
            for (RespClient c : List.of(a, b)) {
                c.send(new String[] {"GET", "k"}, new String[] {"EXISTS", "m"}, new String[] {"SET", "k", "later"}, new String[] {"GET", "k"});
                assertEquals(List.of(OLD, ":0\r\n", "-READONLY persistence failed at seq " + f
                        + "; no writes are accepted until restart\r\n", OLD), c.readTexts(4));
            }
            b.send("INFO", "persistence");
            String info = b.readText();
            assertTrue(info.contains("read_only:1\r\n") && info.contains("failed_from_seq:" + f + "\r\n")
                    && info.contains("persistence:wal\r\n"), info);
            assertEquals(1, log.warnings.size(), log.warnings.toString());
            assertTrue(log.warnings.getFirst().contains("failed at seq " + f), log.warnings.getFirst());
        } finally {
            server.close();
        }
        assertEquals(List.of(), fatals);

        // After a restart the uncertain writes are there from the first on, or not at all; and writes work again.
        for (boolean powerFailure : List.of(true, false)) {
            LogOnTestDisk next = log.restart(powerFailure);
            StrataServer again = start(next, fatals);
            try (RespClient c = new RespClient(again.address())) {
                c.send(new String[] {"GET", "k"}, new String[] {"EXISTS", "m"});
                List<String> found = c.readTexts(2);
                boolean lost = failTheWrite || powerFailure;
                assertEquals(lost ? List.of(OLD, ":0\r\n") : List.of("$5\r\nnewer\r\n", ":1\r\n"), found, "power failure: " + powerFailure);
                c.send("SET", "k", "again");
                assertEquals(OK, c.readText());
            } finally {
                again.close();
            }
        }
        assertEquals(List.of(), fatals);
    }

    @Test
    void aFailedSyncUnderEverysec() throws Exception {
        checkEverysec(false);
    }

    @Test
    void aFailedWriteUnderEverysec() throws Exception {
        checkEverysec(true);
    }

    /** One write is acknowledged and not synced; the next one is being written when the write, or a sync beside it, fails. */
    private static void checkEverysec(boolean failTheWrite) throws Exception {
        LogOnTestDisk log = LogOnTestDisk.createWithOneFile(LogLevel.EVERYSEC);
        List<Throwable> fatals = new ArrayList<>();
        StrataServer server = start(log, fatals);
        long f = 2;
        try (RespClient a = new RespClient(server.address()); RespClient b = new RespClient(server.address())) {
            a.send("SET", "k", "old");
            assertEquals(OK, a.readText());
            log.holdWrites();
            a.send(new String[] {"SET", "k", "new"}, new String[] {"GET", "k"}, new String[] {"MSET", "k", "newer", "m", "1"});
            awaitExecuted(server, 4);
            b.send("GET", "k");
            awaitExecuted(server, 5);
            log.awaitHeld();
            if (failTheWrite) {
                log.failNextWrite();
                assertEquals(0, a.available() + b.available(), "nobody was told anything yet");
                log.release();
            } else {
                log.hold();
                log.advance(Duration.ofSeconds(1));
                TestServer.await("the sync runs beside the write", () -> log.heldCalls() == 2);
                log.failNextSync();
                assertEquals(0, a.available() + b.available(), "nobody was told anything yet");
                log.releaseSyncs();
            }
            assertEquals(List.of(uncertain(f, true), uncertain(f, false), uncertain(f, true)), a.readTexts(3));
            assertEquals(uncertain(f, false), b.readText());
            log.release();
            for (RespClient c : List.of(a, b)) {
                c.send(new String[] {"GET", "k"}, new String[] {"EXISTS", "m"}, new String[] {"SET", "k", "later"});
                assertEquals(List.of(OLD, ":0\r\n", "-READONLY persistence failed at seq " + f
                        + "; no writes are accepted until restart\r\n"), c.readTexts(3));
            }
            TestServer.await("both lines", () -> log.warnings.size() == 2);
            assertTrue(log.warnings.getLast().contains(failTheWrite ? "everything acknowledged before the failure is synced"
                    : "from seq 1 to 1 are not known to be on the disk"), log.warnings.toString());
        } finally {
            server.close();
        }
        assertEquals(List.of(), fatals);

        LogOnTestDisk next = log.restart(true);
        StrataServer again = start(next, fatals);
        try (RespClient c = new RespClient(again.address())) {
            c.send(new String[] {"GET", "k"}, new String[] {"SET", "k", "again"});
            // After a failed sync the acknowledged write may be gone: ADR-003, section 5.
            assertEquals(List.of(failTheWrite ? OLD : "$-1\r\n", OK), c.readTexts(2));
        } finally {
            again.close();
        }
        assertEquals(List.of(), fatals);
    }
}
