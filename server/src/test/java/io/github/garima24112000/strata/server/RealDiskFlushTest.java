package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.CommitStage;
import io.github.garima24112000.strata.engine.DurableLog;
import io.github.garima24112000.strata.engine.ImmediateCommitStage;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.ManualClock;
import io.github.garima24112000.strata.engine.MemtableLimits;
import io.github.garima24112000.strata.engine.StartState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Flushes and deletions of log files on the real disk, not a simulated one (ADR-011, section 11). The same commands go to a server with
 * small memtables in a real directory and to one that keeps everything in memory. Both must answer the same, also after each restart of
 * the first, which then reads its manifest, its tables and the rest of its log.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RealDiskFlushTest {
    private static final int RUNS = 5;
    private static final int BATCHES = 25;
    private static final int BATCH = 20;
    private static final long SEGMENT_BYTES = 1_500;
    private static final MemtableLimits MEMTABLES = new MemtableLimits(Long.MAX_VALUE, 2_000);
    /** Written once, at the start: later they are in the oldest table only. */
    private static final String[][] WRITTEN_ONCE = {{"SET", "once:s", "v"}, {"RPUSH", "once:l", "1", "2", "3"},
        {"HSET", "once:h", "f", "1", "g", "2"}, {"SET", "once:e", "v", "EX", "1000"}};

    private final ManualClock clock = ManualClock.frozenAt(1_000_000_000);
    private final List<Throwable> fatals = new CopyOnWriteArrayList<>();
    private final RecordingLog log = new RecordingLog();

    private StrataServer start(CommitStage stage, StartState state) throws IOException {
        return StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()), stage, state,
                StrataServer.executorSettings(log).withClock(clock), log, fatals::add, ReplyObserver.NONE);
    }

    private static List<String> files(Path directory, String prefix) throws IOException {
        try (Stream<Path> all = Files.list(directory)) {
            return all.map(p -> p.getFileName().toString()).filter(name -> name.startsWith(prefix)).sorted().toList();
        }
    }

    private static void sendToBoth(RespClient disk, RespClient memory, List<String[]> commands, String what) throws IOException {
        disk.send(commands.toArray(String[][]::new));
        List<String> found = disk.readTexts(commands.size());
        memory.send(commands.toArray(String[][]::new));
        List<String> expected = memory.readTexts(commands.size());
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i)[0].equals("DBSIZE")) {
                continue; // also counts expired keys that are not removed yet, and each server removes them at its own time: sameSize
            }
            boolean hash = commands.get(i)[0].equals("HGETALL");
            assertEquals(hash ? pairs(expected.get(i)) : expected.get(i), hash ? pairs(found.get(i)) : found.get(i), what + ", command " + i + ": " + String.join(" ", commands.get(i)));
        }
    }

    /**
     * Both servers must come to a {@code DBSIZE} that counts exactly the keys that are there. The clock stands still, so no more keys
     * expire while the expired ones are removed.
     */
    private static void sameSize(RespClient disk, RespClient memory, String what) throws Exception {
        String[] exists = Stream.concat(Stream.of("EXISTS"), keys().stream()).toArray(String[]::new);
        memory.send(exists);
        String there = memory.readText();
        for (RespClient server : List.of(disk, memory)) {
            server.send(exists);
            assertEquals(there, server.readText(), what);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String size;
            do {
                server.send("DBSIZE");
                size = server.readText();
            } while (!size.equals(there) && System.nanoTime() < end);
            assertEquals(there, size, what + ": DBSIZE of the server " + (server == disk ? "with a disk" : "in memory"));
        }
    }

    private static List<String> keys() {
        return Stream.concat(Stream.of(ParallelClientsTest.KEYS), Stream.of(WRITTEN_ONCE).map(w -> w[1])).toList();
    }

    /** The order of {@code HGETALL} is not defined (ADR-010). The values of this test have no line breaks. */
    private static List<String> pairs(String reply) {
        String[] lines = reply.split("\r\n");
        List<String> all = new ArrayList<>();
        for (int i = 1; i + 3 < lines.length; i += 4) { // length and text of the field, then of its value
            all.add(lines[i + 1] + "=" + lines[i + 3]);
        }
        Collections.sort(all);
        all.addFirst(lines[0]);
        return all;
    }

    private static List<String[]> readAll() {
        List<String[]> reads = new ArrayList<>();
        for (String key : keys()) {
            reads.addAll(List.of(new String[] {"GET", key}, new String[] {"LRANGE", key, "0", "-1"}, new String[] {"HGETALL", key},
                    new String[] {"PTTL", key}));
        }
        return reads;
    }

    @ParameterizedTest
    @EnumSource(LogLevel.class)
    void nothingIsLostOverManyFlushesAndRestarts(LogLevel level, @TempDir Path directory) throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        Set<String> kinds = new TreeSet<>();
        long checkpoint = 0;
        int deleted = 0;
        try (StrataServer memory = start(new ImmediateCommitStage(), StartState.empty());
                RespClient expected = new RespClient(memory.address())) {
            for (int run = 0; run <= RUNS; run++) {
                String what = level + ", seed " + seed + ", run " + run;
                DurableLog opened = DurableLog.open(directory, level, Persistence.DEFAULT.maxDiskBytes(), SEGMENT_BYTES, MEMTABLES,
                        info -> { }, warning -> fatals.add(new AssertionError(warning)));
                List<String> logs = files(directory, "wal-");
                assertTrue(run == 0 || opened.checkpoint() > checkpoint, what + ": K was " + checkpoint + ", is " + opened.checkpoint());
                checkpoint = opened.checkpoint();
                try (StrataServer server = start(opened.stage(), opened.state()); RespClient client = new RespClient(server.address())) {
                    sendToBoth(client, expected, readAll(), what + ", after the start");
                    sameSize(client, expected, what + ", after the start");
                    if (run == RUNS) {
                        break; // the last start only reads
                    }
                    if (run == 0) {
                        sendToBoth(client, expected, List.of(WRITTEN_ONCE), what);
                    }
                    for (int batch = 0; batch < BATCHES; batch++) {
                        List<String[]> commands = new ArrayList<>();
                        for (int i = 0; i < BATCH; i++) {
                            commands.add(CrashHarnessTest.command(random, run, batch * BATCH + i));
                            kinds.add(commands.getLast()[0]);
                        }
                        sendToBoth(client, expected, commands, what + ", batch " + batch);
                        clock.advance(random.nextInt(100));
                    }
                    sameSize(client, expected, what + ", at the end");
                }
                List<String> left = files(directory, "wal-");
                deleted += (int) logs.stream().filter(name -> !left.contains(name)).count();
                assertEquals(List.of(), fatals, what);
            }
        }
        int tables = files(directory, "table-").size();
        System.out.println("real disk, " + level + ": " + RUNS + " restarts, K = " + checkpoint + ", " + tables + " tables, "
                + files(directory, "wal-").size() + " log files");
        assertTrue(tables >= 2 * RUNS, "tables: " + tables);
        assertTrue(deleted >= RUNS, "each run deleted a log file that it had found: " + deleted);
        assertTrue(kinds.containsAll(Set.of("SET", "DEL", "EXPIRE", "PEXPIRE", "PERSIST", "INCR", "MSET", "LPUSH", "RPUSH", "LPOP", "RPOP",
                "HSET", "HDEL")), "writes of every type: " + kinds);
    }
}
