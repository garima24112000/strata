package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.DurableLog;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.MemtableLimits;
import io.github.garima24112000.strata.engine.RealDiskLogs;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The gate of ADR-011, section 1, in a real server: sockets, a real directory, the real clock. Only the writes to the tables are held up.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RealGateTest {
    private static final int CLIENTS = 4;
    private static final int WRITES = 150;
    private static final MemtableLimits MEMTABLES = new MemtableLimits(Long.MAX_VALUE, 4_000);
    private static final Pattern WAITED = Pattern.compile("WARN the flushes are not keeping up: writes have waited for ([0-9]+) ms");
    private static final Pattern CAUGHT_UP = Pattern.compile("the flushes have caught up; writes waited for at most ([0-9]+) ms");

    private final List<Throwable> fatals = new CopyOnWriteArrayList<>();
    private final RecordingLog log = new RecordingLog();
    private final RealDiskLogs.SlowTables tables = new RealDiskLogs.SlowTables();

    private StrataServer start(Path directory, LogLevel level) throws IOException {
        DurableLog opened = tables.open(directory, level, Persistence.DEFAULT.maxDiskBytes(), 1_500, MEMTABLES, log::info, log::warn);
        return StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()), opened.stage(), opened.state(),
                StrataServer.executorSettings(log), log, fatals::add, ReplyObserver.NONE);
    }

    private static int info(RespClient client, String field) throws IOException {
        client.send("INFO");
        Matcher m = Pattern.compile("(?m)^" + field + ":([0-9]+)").matcher(client.readText());
        assertTrue(m.find(), field);
        return Integer.parseInt(m.group(1));
    }

    private long number(Pattern pattern) {
        return log.lines().stream().map(pattern::matcher).filter(Matcher::find).mapToLong(m -> Long.parseLong(m.group(1))).findFirst().orElse(-1);
    }

    private interface Condition {
        boolean holds() throws IOException;
    }

    private static void await(String what, Condition condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.holds()) {
            assertTrue(System.nanoTime() < end, "timed out waiting for: " + what);
            Thread.sleep(5);
        }
    }

    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void writesWaitReadsGoOnAndNothingIsLost(LogLevel level, @TempDir Path directory) throws Exception {
        AtomicInteger acknowledged = new AtomicInteger();
        ExecutorService writers = Executors.newFixedThreadPool(CLIENTS);
        try (StrataServer server = start(directory, level); RespClient reader = new RespClient(server.address())) {
            reader.send("SET", "before", "1");
            assertEquals("+OK\r\n", reader.readText());
            tables.stop();
            List<Future<?>> done = new ArrayList<>();
            for (int client = 0; client < CLIENTS; client++) {
                String key = "n" + client;
                done.add(writers.submit(() -> {
                    try (RespClient c = new RespClient(server.address())) {
                        for (int i = 1; i <= WRITES; i++) {
                            c.send("INCR", key);
                            assertEquals(":" + i + "\r\n", c.readText());
                            acknowledged.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            await("the warning", () -> number(WAITED) >= 0);
            int atWarning = acknowledged.get();
            assertTrue(number(WAITED) >= 2_000 && number(WAITED) < 4_000, "it came after 2 s: " + log.lines());
            assertEquals(2, info(reader, "frozen_memtables"));
            assertEquals(1, info(reader, "flush_stalled"));
            int reads = 0;
            long slowest = 0;
            for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1); System.nanoTime() < end; reads++) {
                long sent = System.nanoTime();
                reader.send("GET", "before");
                assertEquals("$1\r\n1\r\n", reader.readText());
                slowest = Math.max(slowest, System.nanoTime() - sent);
            }
            assertEquals(atWarning, acknowledged.get(), "no write was acknowledged while the gate was closed");
            assertTrue(atWarning < CLIENTS * WRITES && reads > 100, "writes wait and reads go on: " + atWarning + " writes, " + reads + " reads");

            tables.goOn();
            for (Future<?> each : done) {
                each.get(20, TimeUnit.SECONDS);
            }
            assertEquals(CLIENTS * WRITES, acknowledged.get());
            await("the end of the warning", () -> number(CAUGHT_UP) >= 0);
            assertTrue(number(CAUGHT_UP) >= number(WAITED), log.lines()::toString);
            assertEquals(0, info(reader, "flush_stalled"));
            await("the flushes", () -> info(reader, "frozen_memtables") == 0);
            int written = info(reader, "tables");
            assertTrue(written > 2, "tables: " + written);
            System.out.println("the gate, " + level + ": " + atWarning + " writes acknowledged before it closed; warning after " + number(WAITED)
                    + " ms; " + reads + " reads in 1 s while it was closed, the slowest " + slowest / 1_000 + " us; writes waited for at most "
                    + number(CAUGHT_UP) + " ms; " + written + " tables afterwards");
        } finally {
            tables.goOn();
            writers.shutdownNow();
        }
        try (StrataServer server = start(directory, level); RespClient reader = new RespClient(server.address())) {
            for (int client = 0; client < CLIENTS; client++) {
                reader.send("GET", "n" + client);
                assertEquals("$3\r\n" + WRITES + "\r\n", reader.readText());
            }
        }
        assertEquals(List.of(), fatals);
    }
}
