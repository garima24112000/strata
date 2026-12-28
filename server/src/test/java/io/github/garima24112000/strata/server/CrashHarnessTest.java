package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.DurableLog;
import io.github.garima24112000.strata.engine.LogRecords;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.engine.TablesAlone;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.server.CrashHistory.Outcome;
import io.github.garima24112000.strata.server.CrashServer.Replied;
import io.github.garima24112000.strata.server.History.End;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.History.Start;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The crash harness at both levels (ADR-004, section 10): a server process is killed with {@code kill -9} while
 * clients write, started again on the same directory, and everything in it is read back and explained ({@link CrashHistory}).
 *
 * <p>It cannot find a missing sync: after {@code kill -9} the system still has every written byte. {@code LogStageTest} does that.
 *
 * <p>A failure prints its seed and keeps the directory with the log, both servers' output and the history.
 */
@Tag("layer-independent") // the cycles take turns between both layers: runs once, in :server:test
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CrashHarnessTest {
    private static final int CYCLES = 10;
    private static final long BEGAN = System.nanoTime();
    private static final long B = 32L << 20;
    /** About 5 records, so that the log spends much of its time starting files and kills hit that too. Only this test sets it. */
    static final long SEGMENT_BYTES = 500;
    /** About 20 records, so that most servers write many tables and delete log files. */
    private static final long MEMTABLE_BYTES = 4_000;
    /** One server in so many has the sizes of the production server, and goes on with the files of the others. */
    private static final int SHIPPED_EVERY = 5;
    private static final int CLIENTS = 8;
    /** The kill comes after 1 to this many replies: after so many, not after a time, so a slow machine tests the same. */
    private static final int MOST_REPLIES = 1_200;
    /**
     * Then a wait of up to this long, about two changes of file. A reply leaves at a fixed point of the log's work, and without the
     * wait every kill would hit the point just after it.
     */
    private static final long MOST_WAIT_NANOS = 20_000_000;
    /** Two clients send up to this many commands at once, the others one: more would leave too much unknown after the kill. */
    private static final int MOST_AT_ONCE = 4;

    /** Planted W19 at {@code everysec}. {@link CrashCycles} runs many more of these. */
    @ParameterizedTest
    @EnumSource(names = {"ALWAYS", "EVERYSEC"})
    void everyAcknowledgedWriteSurvivesAKill(Persistence.Durability level) throws Exception {
        long seed = new Random().nextLong();
        Tally tally = cycles(level, CYCLES, seed);
        System.out.println("crash harness: " + option(level) + ", seed " + seed + ", " + tally);
        assertTrue(tally.writes() > 50 && tally.expiriesRead() > 0, "seed " + seed + ": the run wrote enough and read keys with an expiry: " + tally);
        assertTrue(tally.files() > CYCLES, "seed " + seed + ": new files were started: " + tally);
        assertTrue(tally.tables() > CYCLES && tally.deletedLogs() > CYCLES, "seed " + seed + ": flushes and deletions: " + tally);
    }

    /**
     * What the cycles on one directory did; every kill was explained and every acknowledged write kept, or there is no tally.
     *
     * @param acknowledged writes whose reply a client received before the kill
     * @param found writes in the log whose reply had not been released
     * @param newFiles kills while a new log file had no record yet
     * @param tables tables listed at the end
     * @param deletedLogs log files that had been deleted by then
     * @param inFlush kills after which a table or a manifest was unfinished or not in use yet
     * @param inDeletion kills after which a log file was there that nobody needed any more
     * @param lost acknowledged writes that a power failure took; only {@code everysec} allows any
     */
    record Tally(int kills, long writes, long acknowledged, long replies, long found, long files, int newFiles, long expiriesRead,
            long tables, long deletedLogs, int inFlush, int inDeletion, long lost) {
        static final Tally NONE = new Tally(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        Tally plus(Tally t) {
            return new Tally(kills + t.kills, writes + t.writes, acknowledged + t.acknowledged, replies + t.replies, found + t.found,
                    files + t.files, newFiles + t.newFiles, expiriesRead + t.expiriesRead, tables + t.tables, deletedLogs + t.deletedLogs,
                    inFlush + t.inFlush, inDeletion + t.inDeletion, lost + t.lost);
        }

        @Override
        public String toString() {
            return kills + " kills, " + writes + " writes, " + acknowledged + " of them acknowledged and all kept, " + replies + " replies, "
                    + found + " writes found without a reply, " + files + " log files, " + newFiles + " kills while a new file had no record yet, "
                    + tables + " tables, " + deletedLogs + " log files deleted, " + inFlush + " kills in the middle of a flush, " + inDeletion
                    + " before the end of a deletion";
        }
    }

    /**
     * @param segmentBytes when a new log file starts
     * @param memtableBytes when a memtable is written into a table; 0 for the production server's
     */
    record Sizes(long segmentBytes, long memtableBytes) {
        private static final Sizes SMALL = new Sizes(SEGMENT_BYTES, MEMTABLE_BYTES);
        private static final Sizes SHIPPED = new Sizes(DurableLog.DEFAULT_SEGMENT_BYTES, 0);
    }

    /** Where the server's data is, and what else happens around a kill. */
    interface Volume {
        /** The system's own: a kill loses nothing. */
        Volume PLAIN = new Volume() {
        };

        /** @param directory where the harness keeps its files */
        default Path data(Path directory) {
            return directory.resolve("data");
        }

        /** For the next server, and the one that reads everything after its kill. */
        default Sizes sizes(Random random) {
            return random.nextInt(SHIPPED_EVERY) == 0 ? Sizes.SHIPPED : Sizes.SMALL;
        }

        /** Just before the kill, while the clients go on. */
        default void beforeKill(Path data, long wait) throws Exception {
            long end = System.nanoTime() + wait;
            while (System.nanoTime() < end) {
                LockSupport.parkNanos(end - System.nanoTime());
            }
        }

        /** The server is dead. Returns how many bytes of the log this took away. */
        default long afterKill(Path data) throws Exception {
            return 0;
        }

        /** Whether what was not synced is gone after {@link #afterKill}. */
        default boolean losesPower() {
            return false;
        }
    }

    /** Kills and starts the server this many times on one directory, and checks each time and at the end. */
    static Tally cycles(Persistence.Durability level, int cycles, long seed) throws Exception {
        return cycles(level, cycles, seed, Volume.PLAIN);
    }

    static Tally cycles(Persistence.Durability level, int cycles, long seed, Volume volume) throws Exception {
        Path directory = directory("cycles-" + option(level), seed);
        Path data = volume.data(directory);
        Random random = new Random(seed);
        List<Op> history = new ArrayList<>();
        List<Start> starts = new ArrayList<>();
        State state = State.EMPTY;
        int found = 0;
        int answered = 0;
        int newFiles = 0;
        int files = 0;
        int inFlush = 0;
        int inDeletion = 0;
        long acknowledgedLost = 0;
        TablesAlone tables = null;
        Path deleted = directory.resolve("deleted");
        HistoryChecker all = new HistoryChecker(State.EMPTY); // for the tables, which may hold less than the start before found
        try {
            for (int cycle = 0; cycle < cycles; cycle++) {
                String context = "seed " + seed + ", cycle " + cycle + ", kept in " + directory + ": ";
                ServerConfig.Layer layer = ServerConfig.Layer.values()[cycle % 2];
                Sizes sizes = volume.sizes(random);
                Start start = run(directory, cycle, level, layer, state.seq(), random, volume, sizes);
                long lost = volume.afterKill(data);
                Path copy = directory.resolve("copy-" + cycle);
                copyLog(data, copy);
                tables = TablesAlone.in(copy);
                inFlush += tables.inAFlush() ? 1 : 0;
                inDeletion += tables.leftoverLogs() > 0 ? 1 : 0;
                Path log = wholeLog(deleted, copy, directory.resolve("log-" + cycle));
                LogRecords records = LogRecords.of(log);
                Map<Long, Long> times = records.times();
                newFiles += lastFileHasNoRecord(copy, times.size()) ? 1 : 0;
                files = logFiles(log).size();

                Start after = readBack(directory, cycle, level, layer, volume, sizes);
                long through = after.fromSeq();
                assertTrue(through >= state.seq(), context + "the log ends at seq " + through + ", and the start before had found " + state.seq());
                assertTrue(lost <= B, context + lost + " bytes of the log are lost");
                if (volume.losesPower()) {
                    HistoryFile.write(new History(List.of(start)), directory.resolve("everything-" + cycle + ".txt"));
                    List<Entry> left = CrashHistory.afterPowerFailure(start, through);
                    acknowledgedLost += start.entries().stream().filter(e -> e.reply() != null && e.outcome() != History.Outcome.UNCERTAIN
                            && e.seq() > through).count();
                    start = new Start(level, B, start.fromSeq(), left, killed(start.fromSeq(), left));
                }
                start = new Start(start.level(), start.limit(), start.fromSeq(), start.entries(), start.end().withCheckpoint(tables.checkpoint()));
                Outcome outcome = CrashHistory.explain(state, start, through, records, after.entries().stream().map(Entry::op).toList());
                starts.add(CrashHistory.resolved(start, outcome, times));
                starts.add(after);
                Files.write(directory.resolve("problems-" + cycle + ".txt"), outcome.problems());
                HistoryFile.write(new History(starts), directory.resolve("history.txt"));
                assertEquals(List.of(), outcome.problems(), context);
                assertEquals(times.size(), through, context + "one record in the log for each seq");
                history.addAll(outcome.ops());
                assertTrue(all.run(outcome.ops().stream().filter(op -> op.seq() != 0).toList(), 0), context + all.problems());
                assertEquals(List.of(), all.afterCrash(PowerLossRun.tables(tables), through, through), context + "the tables alone (R8)");
                state = outcome.end();
                found += outcome.found();
                answered += (int) start.entries().stream().filter(Entry::released).count();
                delete(copy); // explained: the next copy has all of it and more
                delete(log);
            }
            String whole = "seed " + seed + ", all cycles as one history, kept in " + directory;
            assertEquals(List.of(), HistoryChecker.check(history, 0), whole);
            assertEquals(List.of(), HistoryChecker.check(HistoryFile.read(directory.resolve("history.txt"))), whole);
        } catch (Throwable e) {
            System.err.println("crash harness: failed with seed " + seed + "; kept in " + directory.toAbsolutePath());
            throw e;
        }
        long expiriesRead = history.stream().filter(op -> op.command() instanceof Command.Ttl && op.received() instanceof Result.Int(long ms)
                && ms > 0).count();
        long acknowledged = history.stream().filter(op -> op.seq() != 0 && op.received() != null).count();
        int deletedLogs = Files.isDirectory(deleted) ? logFiles(deleted).size() : 0;
        delete(directory);
        return new Tally(cycles, state.seq(), acknowledged, answered, found, files, newFiles, expiriesRead, tables == null ? 0 : tables.tables(),
                deletedLogs, inFlush, inDeletion, acknowledgedLost);
    }

    private static String option(Persistence.Durability level) {
        return level.name().toLowerCase(Locale.ROOT);
    }

    static List<Path> logFiles(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".log")).sorted().toList();
        }
    }

    /** A file's name has the seq of its first record. */
    private static boolean lastFileHasNoRecord(Path directory, long lastSeq) throws IOException {
        return Long.parseLong(logFiles(directory).getLast().getFileName().toString().replaceAll("[^0-9]", "")) > lastSeq;
    }

    /** What one client sent and what it received; the replies are the first ones' of the commands. */
    private static final class Sent {
        final List<String[]> commands = new ArrayList<>();
        final List<Result> replies = new ArrayList<>();
        final List<Long> sentAt = new ArrayList<>();
        final List<Long> receivedAt = new ArrayList<>();

        /** What is known about one command. {@code replied} is null if the server released no reply to it. */
        Entry entry(int client, int i, Replied replied) {
            List<byte[]> args = Stream.of(commands.get(i)).map(a -> a.getBytes(StandardCharsets.US_ASCII)).toList();
            boolean arrived = i < replies.size();
            return new Entry(client, i, args, replied == null ? History.Outcome.UNCERTAIN : replied.outcome(),
                    replied == null ? Entry.UNKNOWN : replied.seq(), replied == null ? Entry.UNKNOWN : replied.position(),
                    replied == null ? Entry.UNKNOWN : replied.time(), sentAt.get(i), arrived ? receivedAt.get(i) : Entry.UNKNOWN,
                    arrived ? replies.get(i) : null);
        }
    }

    private static long clock() {
        return System.nanoTime() - BEGAN;
    }

    /** One server's life under load, up to the kill. */
    private static Start run(Path directory, int cycle, Persistence.Durability level, ServerConfig.Layer layer, long fromSeq, Random random,
            Volume volume, Sizes sizes) throws Exception {
        Path replies = directory.resolve("replies-" + cycle);
        Process server = start(directory, "load-" + cycle, replies, level, layer, volume, sizes);
        int kill = 1 + random.nextInt(MOST_REPLIES);
        long wait = random.nextLong(MOST_WAIT_NANOS);
        long seed = random.nextLong();
        AtomicInteger received = new AtomicInteger();
        List<Future<Sent>> clients = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            InetSocketAddress address = address(server, directory.resolve("load-" + cycle + ".log"));
            for (int i = 0; i < CLIENTS; i++) {
                int client = number(cycle, i);
                int atOnce = i < 2 ? MOST_AT_ONCE : 1;
                clients.add(pool.submit(() -> load(address, client, atOnce, new Random(seed + client), () -> {
                    if (received.incrementAndGet() == kill) {
                        try {
                            volume.beforeKill(volume.data(directory), wait);
                        } catch (Exception e) {
                            throw new AssertionError("before the kill: " + e, e);
                        } finally {
                            server.destroyForcibly(); // SIGKILL
                        }
                    }
                })));
            }
            for (Future<Sent> client : clients) {
                client.get();
            }
        } finally {
            server.destroyForcibly();
        }
        assertEquals(128 + 9, server.waitFor(), "the server was killed, and did not end by itself");

        List<Entry> entries = new ArrayList<>();
        Map<Integer, List<Replied>> released = CrashServer.read(replies);
        for (int i = 0; i < CLIENTS; i++) {
            Sent sent = clients.get(i).get();
            List<Replied> known = released.getOrDefault(number(cycle, i), List.of());
            assertTrue(known.size() >= sent.replies.size(), "every reply a client received was recorded before it left");
            for (int k = 0; k < sent.commands.size(); k++) {
                entries.add(sent.entry(number(cycle, i), k, k < known.size() ? known.get(k) : null));
            }
        }
        return new Start(level, B, fromSeq, entries, killed(fromSeq, entries));
    }

    /** Everything a client was told about was committed. More may have been: a kill leaves nobody who knows. */
    private static End killed(long fromSeq, List<Entry> entries) {
        long committed = entries.stream().filter(Entry::released).mapToLong(Entry::seq).max().orElse(0);
        return new End(History.How.KILL, Math.max(fromSeq, committed), 0, false, 0);
    }

    /** Sends commands until the connection ends. */
    private static Sent load(InetSocketAddress address, int client, int atOnce, Random random, Runnable onReply) {
        Sent sent = new Sent();
        try (RespClient c = new RespClient(address)) {
            c.send("ECHO", Integer.toString(client));
            c.read();
            while (true) {
                String[][] batch = new String[1 + random.nextInt(atOnce)][];
                for (int i = 0; i < batch.length; i++) {
                    batch[i] = command(random, client, sent.commands.size());
                    sent.commands.add(batch[i]);
                    sent.sentAt.add(clock());
                }
                c.send(batch);
                for (int i = 0; i < batch.length; i++) {
                    sent.replies.add(HistoryChecker.toResult(c.read()));
                    sent.receivedAt.add(clock());
                    onReply.run();
                }
            }
        } catch (IOException killed) {
            return sent;
        }
    }

    /** Also the load of {@link PowerLossRun}. */
    static String[] command(Random random, int client, int i) {
        String key = ParallelClientsTest.KEYS[random.nextInt(ParallelClientsTest.KEYS.length)];
        if (random.nextInt(15) == 0) { // an expiry that outlives the restart
            return random.nextBoolean() ? new String[] {"SET", key, client + "." + i, "EX", "1000"} : new String[] {"EXPIRE", key, "1000"};
        }
        while (true) {
            String[] command = ParallelClientsTest.randomCommand(random, client, i);
            if (!command[0].equals("INFO")) { // it shows the commit point, which may lie before its position
                return command;
            }
        }
    }

    /** Starts the server again, reads every key, and stops it with another kill. */
    private static Start readBack(Path directory, int cycle, Persistence.Durability level, ServerConfig.Layer layer, Volume volume,
            Sizes sizes) throws Exception {
        Path replies = directory.resolve("replies-after-" + cycle);
        Process server = start(directory, "after-" + cycle, replies, level, layer, volume, sizes);
        int client = number(cycle, CLIENTS);
        Sent sent = new Sent();
        List<String[]> commands = sent.commands;
        for (String key : ParallelClientsTest.KEYS) {
            commands.addAll(List.of(new String[] {"GET", key}, new String[] {"LRANGE", key, "0", "-1"}, new String[] {"HGETALL", key},
                    new String[] {"PTTL", key}));
        }
        commands.add(new String[] {"DBSIZE"});
        long through;
        try (RespClient c = new RespClient(address(server, directory.resolve("after-" + cycle + ".log")))) {
            c.send("ECHO", Integer.toString(client));
            c.read();
            commands.forEach(command -> sent.sentAt.add(clock()));
            c.send(commands.toArray(String[][]::new));
            for (int i = 0; i < commands.size(); i++) {
                sent.replies.add(HistoryChecker.toResult(c.read()));
                sent.receivedAt.add(clock());
            }
            c.send("INFO", "persistence");
            String info = new String(((BulkString) c.read()).toByteArray(), StandardCharsets.UTF_8);
            through = info.lines().filter(l -> l.startsWith("last_assigned_seq:")).mapToLong(l -> Long.parseLong(l.substring(18))).sum();
        } finally {
            server.destroyForcibly().waitFor();
        }
        List<Replied> known = CrashServer.read(replies).get(client);
        List<Entry> entries = IntStream.range(0, commands.size()).mapToObj(i -> sent.entry(client, i, known.get(i))).toList();
        return new Start(level, B, through, entries, killed(through, entries));
    }

    /** A connection's number, different in every cycle. */
    private static int number(int cycle, int client) {
        return cycle * 100 + client;
    }

    // ---- processes and files

    private static Process start(Path directory, String name, Path replies, Persistence.Durability level, ServerConfig.Layer layer,
            Volume volume, Sizes sizes) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", System.getProperty("java.class.path"), CrashServer.class.getName(),
                replies.toString(), Long.toString(sizes.segmentBytes()), Long.toString(sizes.memtableBytes()),
                directory.resolve("deleted").toString(), "--port", "0", "--durability", option(level), "--server",
                Main.layerName(layer), "--dir", volume.data(directory).toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile()).start();
    }

    private static InetSocketAddress address(Process server, Path output) {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), OutOfMemoryExitTest.awaitPort(server, output));
    }

    /** Under the module's build directory, where a failed run stays and ci.sh saves it with the reports. */
    private static Path directory(String name, long seed) throws IOException {
        return Files.createDirectories(Path.of("build", "reports", "crash", name + "-" + Long.toHexString(seed)));
    }

    /** The log from seq 1 on: the files that were deleted, and those of {@code copy}. Without the tables, so it says nothing about them. */
    private static Path wholeLog(Path deleted, Path copy, Path to) throws IOException {
        Files.createDirectories(to);
        List<Path> files = new ArrayList<>(Files.isDirectory(deleted) ? logFiles(deleted) : List.of());
        files.addAll(logFiles(copy)); // these last: a deletion that was interrupted has left one in both
        for (Path file : files) {
            Files.deleteIfExists(to.resolve(file.getFileName()));
            Files.createLink(to.resolve(file.getFileName()), file);
        }
        return to;
    }

    private static void copyLog(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> files = Files.list(from)) {
            for (Path file : files.filter(f -> !f.getFileName().toString().equals("LOCK")).toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }

    private static void delete(Path directory) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            files.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        }
    }

    // ---- the server people run

    /** The production start script, on each layer: every value whose SET got an OK is there after the kill. */
    @ParameterizedTest
    @EnumSource(names = {"ALWAYS", "EVERYSEC"})
    void theInstalledServerKeepsAcknowledgedWrites(Persistence.Durability level) throws Exception {
        long seed = new Random().nextLong();
        Path directory = directory("installed-" + option(level), seed);
        Random random = new Random(seed);
        int kept = 0;
        for (ServerConfig.Layer layer : ServerConfig.Layer.values()) {
            Process server = startInstalled(directory, "load-" + layer, level, layer);
            int kill = 1 + random.nextInt(150);
            int acknowledged = 0;
            try (RespClient c = new RespClient(address(server, directory.resolve("load-" + layer + ".log")))) {
                while (true) {
                    c.send("SET", layer + "." + acknowledged, "v" + acknowledged);
                    if (acknowledged == kill) {
                        server.toHandle().destroyForcibly();
                    }
                    assertEquals("+OK\r\n", c.readText());
                    acknowledged++;
                }
            } catch (IOException killed) {
                assertTrue(acknowledged >= kill, "seed " + seed + ": killed after " + kill + " replies, not before: " + acknowledged);
            } finally {
                server.destroyForcibly().waitFor();
            }
            Process again = startInstalled(directory, "after-" + layer, level, layer);
            try (RespClient c = new RespClient(address(again, directory.resolve("after-" + layer + ".log")))) {
                for (int i = 0; i < acknowledged; i++) {
                    c.send("GET", layer + "." + i);
                    String value = "v" + i;
                    assertEquals("$" + value.length() + "\r\n" + value + "\r\n", c.readText(), "seed " + seed + ", kept in " + directory);
                }
            } finally {
                again.destroyForcibly().waitFor();
            }
            kept += acknowledged;
        }
        System.out.println("crash harness: " + option(level) + ", seed " + seed + ", the installed server kept all " + kept + " acknowledged writes over 2 kills");
        delete(directory);
    }

    private static Process startInstalled(Path directory, String name, Persistence.Durability level, ServerConfig.Layer layer) throws IOException {
        ProcessBuilder start = new ProcessBuilder(Path.of(System.getProperty("strata.production.install"), "bin", "server").toString(),
                "--port", "0", "--durability", option(level), "--server", Main.layerName(layer), "--dir", directory.resolve("data").toString());
        start.environment().put("JAVA_HOME", System.getProperty("java.home"));
        return start.redirectErrorStream(true).redirectOutput(directory.resolve(name + ".log").toFile()).start();
    }
}
