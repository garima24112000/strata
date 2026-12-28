package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.ManualClock;
import io.github.garima24112000.strata.engine.MemtableLimits;
import io.github.garima24112000.strata.engine.PowerLossMachine;
import io.github.garima24112000.strata.engine.PowerLossMachine.Began;
import io.github.garima24112000.strata.engine.PowerLossMachine.Committed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Cut;
import io.github.garima24112000.strata.engine.PowerLossMachine.Failed;
import io.github.garima24112000.strata.engine.PowerLossMachine.Flushed;
import io.github.garima24112000.strata.engine.PowerLossMachine.LeftOver;
import io.github.garima24112000.strata.engine.PowerLossMachine.Recovered;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.engine.TablesAlone;
import io.github.garima24112000.strata.server.History.End;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.History.How;
import io.github.garima24112000.strata.server.History.Outcome;
import io.github.garima24112000.strata.server.History.Start;
import io.github.garima24112000.strata.server.HistoryChecker.Broken;
import io.github.garima24112000.strata.server.HistoryChecker.Crash;
import io.github.garima24112000.strata.server.HistoryChecker.Found;
import io.github.garima24112000.strata.server.HistoryChecker.KeyState;
import io.github.garima24112000.strata.server.HistoryChecker.Need;
import io.github.garima24112000.strata.server.HistoryChecker.Problem;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import io.github.garima24112000.strata.server.HistoryChecker.Tables;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The real server on a machine that can lose its power (ADR-005, sections 2 and 4): clients load it, and afterwards a power failure at
 * every call to the disk is judged by {@link HistoryChecker}. The server can also be started again: after a process crash on the same
 * disk, or after one of the power failures.
 */
final class PowerLossRun {
    /** All states are tried at a power failure with at most this many loose pieces (ADR-005, section 2). */
    private static final int ALL_STATES = 8;
    /** One place in this many also gets a state in which synced bytes were destroyed. */
    private static final int HARMED_EVERY = 4;
    /** A run that has found a failure judges only this many more states: enough to see what else is wrong. */
    private static final int MORE_AFTER_A_FAILURE = 1_000;
    private static final int CLIENTS = 8;
    private static final int MOST_AT_ONCE = 4;
    private static final int CALLS_SHOWN = 25;
    private static final int FIRST_TIME = 1_000_000;

    /**
     * @param limit B, at {@code everysec}
     * @param padding values are longer by up to this many bytes
     * @param syncNanos a sync takes up to twice this long
     * @param memtableBytes the charge, or the bytes in the log, at which a memtable is frozen and written into a table; 0 for the
     *     production server's, which no run reaches
     */
    record Setting(Persistence.Durability level, ServerConfig.Layer layer, long limit, long segmentBytes, int padding, long syncNanos,
            long memtableBytes) {
        PowerLossMachine.Settings machine() {
            return new PowerLossMachine.Settings(level == Persistence.Durability.ALWAYS ? LogLevel.ALWAYS : LogLevel.EVERYSEC, segmentBytes,
                    limit, memtableBytes == 0 ? MemtableLimits.DEFAULT : new MemtableLimits(memtableBytes, memtableBytes));
        }
    }

    /** What the clients send. */
    interface Load {
        String[] command(Random random, int client, int index);
    }

    /** Noted before a reply leaves. */
    private record Released(int client, int index) {
    }

    /** What the reply to a command relied on: everything up to {@code seq}. The command is decoded only when it is needed: it may be long. */
    private record Reliance(long seq, Entry entry) {
        private static final Reliance NOTHING = new Reliance(0, null);

        private Need need() {
            return entry == null ? Need.NOTHING : new Need(seq, entry.op());
        }
    }

    /**
     * What one or more checks saw.
     *
     * @param cuts places at which the power failed
     * @param mostPieces the most loose pieces at one of them
     * @param loaded places with more than one loose piece
     * @param mostLost the most log bytes of committed writes that were lost
     * @param fromTables states whose start read tables; each time the tables alone were compared with the writes up to K
     * @param torn states with a torn sector in a file that is there
     * @param tornTables of them, those where it is in a table, and {@code tornManifests} in a manifest
     * @param oldBlocks states in which a file shows a block of one that is gone
     * @param tables tables written by the servers
     * @param deletedLogs log files that they deleted
     */
    record Tally(int runs, int commands, long writes, int cuts, int loaded, int mostPieces, long states, long harmed, long mostLost,
            long fromTables, long torn, long tornTables, long tornManifests, long oldBlocks, long tables, long deletedLogs) {
        static final Tally NONE = new Tally(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        Tally(int runs, int commands, long writes, int cuts, int loaded, int mostPieces, long states, long harmed, long mostLost, long fromTables) {
            this(runs, commands, writes, cuts, loaded, mostPieces, states, harmed, mostLost, fromTables, 0, 0, 0, 0, 0, 0);
        }

        /** Of one state. */
        static Tally of(LeftOver left, long fromTables) {
            String torn = left.torn();
            return new Tally(0, 0, 0, 0, 0, 0, 1, 0, 0, fromTables, torn == null ? 0 : 1, torn != null && torn.startsWith("table-") ? 1 : 0,
                    torn != null && torn.startsWith("MANIFEST") ? 1 : 0, left.oldBlocks() ? 1 : 0, 0, 0);
        }

        static Tally of(Flushed flushed) {
            return new Tally(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, flushed.tables(), flushed.deletedLogs());
        }

        Tally plus(Tally t) {
            return new Tally(runs + t.runs, commands + t.commands, writes + t.writes, cuts + t.cuts, loaded + t.loaded,
                    Math.max(mostPieces, t.mostPieces), states + t.states, harmed + t.harmed, Math.max(mostLost, t.mostLost),
                    fromTables + t.fromTables, torn + t.torn, tornTables + t.tornTables, tornManifests + t.tornManifests,
                    oldBlocks + t.oldBlocks, tables + t.tables, deletedLogs + t.deletedLogs);
        }

        @Override
        public String toString() {
            return runs + " runs, " + commands + " commands, " + writes + " writes, " + cuts + " power failures (" + loaded
                    + " with several loose pieces, at most " + mostPieces + "), " + states + " states checked (" + fromTables + " with tables; " + torn
                    + " with a torn sector, of these " + tornTables + " in a table and " + tornManifests + " in a manifest; " + oldBlocks
                    + " with old blocks), " + harmed
                    + " with synced bytes destroyed, at most " + mostLost + " committed bytes lost, " + tables
                    + " tables written, " + deletedLogs + " log files deleted";
        }
    }

    private final Setting setting;
    private final Random random;
    private final String name;
    private final Path directory;
    /** Goes on by 1 ms with each reading, so keys expire during a run. */
    private final ManualClock clock = ManualClock.frozenAt(FIRST_TIME);
    private final long began = System.nanoTime();
    private final HistoryChecker checker = new HistoryChecker(State.EMPTY);
    /** The starts so far; the last one's end says only what is known without another crash. */
    private final List<Start> starts = new ArrayList<>();
    /** What the reply to each command relied on, from its start on. */
    private final Map<Released, Reliance> relied = new HashMap<>();
    /** Before the record of the disk begins. */
    private Reliance neededBefore = Reliance.NOTHING;
    private long committedBefore;
    /** How many starts the record of the disk holds. */
    private int startsOnDisk = 1;
    private PowerLossMachine machine;
    private int nextClient;
    private final Map<Broken, List<String>> problems = new EnumMap<>(Broken.class);
    private Tally tally = Tally.NONE;
    private int moreStates = MORE_AFTER_A_FAILURE;
    /** Runs in the middle of every sync, on the thread that syncs. */
    private volatile Runnable duringSync = () -> { };

    /** @param directory where a failure is kept, in a directory of its own */
    PowerLossRun(String name, Setting setting, long seed, Path directory) throws IOException {
        this.setting = setting;
        this.random = new Random(seed);
        this.name = name + ", " + setting + ", seed " + seed;
        clock.tickPerReading(true);
        this.directory = directory.resolve(name + "-" + Long.toHexString(seed));
        Random syncs = new Random(seed + 1);
        this.machine = new PowerLossMachine(setting.machine(), () -> {
            duringSync.run();
            synchronized (syncs) {
                return setting.syncNanos() == 0 ? 0 : syncs.nextLong(2 * setting.syncNanos());
            }
        });
    }

    /** How many starts ended after a failure of the log. */
    long failures() {
        return starts.stream().filter(start -> start.end().failedFrom() != 0).count();
    }

    /** What was wrong, by the promise that was broken. */
    Map<Broken, List<String>> problems() {
        return problems;
    }

    Tally tally() {
        return tally;
    }

    // ---- load

    /** The commands of the crash harness, with longer values, and without {@code INFO}. */
    static Load mixed(int padding) {
        return (random, client, index) -> {
            String[] command = CrashHarnessTest.command(random, client, index);
            for (int i = 2; padding > 0 && i < command.length; i++) {
                if (command[i].startsWith(client + "." + index)) {
                    command[i] += "x".repeat(random.nextInt(padding));
                }
            }
            return command;
        };
    }

    /** Mostly {@code MSET} of the same three keys: each writes one value to all of them, so half of one is easy to see. */
    static Load msets(int padding) {
        return (random, client, index) -> {
            if (random.nextInt(4) == 0) {
                return new String[] {"MGET", "a", "b", "c"};
            }
            String value = client + "." + index + "x".repeat(random.nextInt(padding));
            return new String[] {"MSET", "a", value, "b", value, "c", value};
        };
    }

    /** Only long values, to reach a large B with few commands. */
    static Load large(int bytes) {
        return (random, client, index) -> new String[] {"SET", "k" + client, client + "." + index + "x".repeat(bytes)};
    }

    private static final class Sent {
        private final int client;
        private final List<Entry> entries = new ArrayList<>();

        private Sent(int client) {
            this.client = client;
        }
    }

    /**
     * What happens while the clients run. Each number is one of replies; 0 for never.
     *
     * @param tableFirst the crash also waits until a flush has installed a table
     * @param crashAfterFailure counted from the first reply that tells of a failure of the log, that one included
     */
    record Events(int failSyncAfter, int crashAfter, boolean tableFirst, int crashAfterFailure) {
        static final Events NONE = new Events(0, 0);

        Events(int failSyncAfter, int crashAfter) {
            this(failSyncAfter, crashAfter, false, 0);
        }

        /** The clients stop after so many replies, or later, when there is a table: no number of replies says when a flush has ended. */
        static Events crashAfterATable(int replies) {
            return new Events(0, replies, true, 0);
        }

        /** For a failure on a thread of the server's own, which happens at a time of its own too. */
        static Events crashAfterFailure(int replies) {
            return new Events(0, 0, false, replies);
        }
    }

    /**
     * Starts the server, reads every key, lets the clients send {@code commands} commands, and checks every reply. Returns what the next
     * process finds if this one crashed on the way, or null.
     */
    PowerLossMachine.Crashed load(Load load, int commands, Events events) throws Exception {
        return load(load, CLIENTS, commands, events);
    }

    /**
     * One client writes while a sync runs, and again after it: the second write must not say that the first one is synced. The client waits
     * for the sync and the sync for the client, so this happens in every run. For {@code everysec}, with B of 20,000 bytes.
     */
    void writeDuringASync() throws Exception {
        CountDownLatch syncing = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        load((r, client, index) -> {
            switch (index) {
                case 0 -> duringSync = () -> { // the first write is more than half of B, so its sync starts at once
                    syncing.countDown();
                    await(written);
                };
                case 1 -> await(syncing);
                default -> { // the second write has its reply
                    duringSync = () -> { };
                    written.countDown();
                    while (machine.stage().logInfo().durableSeq() < 1) {
                        Thread.onSpinWait();
                    }
                }
            }
            // The later ones have sectors of their own, so either can be lost without the other.
            return new String[] {"SET", "k" + index, client + "." + index + "x".repeat(index == 0 ? 11_000 : 1_200)};
        }, 1, 3, Events.NONE);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "the client and the sync wait for each other");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private PowerLossMachine.Crashed load(Load load, int count, int commands, Events events) throws Exception {
        PowerLossMachine now = machine;
        long fromSeq = now.state().lastSeq();
        Map<Long, List<Reply>> replies = new ConcurrentHashMap<>();
        Map<Long, Integer> names = new ConcurrentHashMap<>();
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        RecordingLog lines = new RecordingLog();
        StrataServer server = StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(setting.layer()), now.stage(),
                now.state(), StrataServer.executorSettings(lines).withClock(clock), lines, fatals::add, (id, command, reply) -> {
                    if (names.containsKey(id)) {
                        List<Reply> all = replies.get(id);
                        now.note(new Released(names.get(id), all.size()));
                        all.add(reply);
                    } else { // a client's first command is its name
                        replies.put(id, new ArrayList<>());
                        names.put(id, Integer.parseInt(new String(((Command.Echo) command).message(), StandardCharsets.US_ASCII)));
                    }
                });
        AtomicInteger received = new AtomicInteger();
        AtomicInteger sinceFailure = new AtomicInteger();
        List<PowerLossMachine.Crashed> crashed = new CopyOnWriteArrayList<>();
        List<Future<Sent>> clients = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<String[]> reads = new ArrayList<>();
            for (String key : ParallelClientsTest.KEYS) {
                reads.addAll(List.of(new String[] {"GET", key}, new String[] {"LRANGE", key, "0", "-1"}, new String[] {"HGETALL", key},
                        new String[] {"PTTL", key}));
            }
            Load readBack = (r, client, index) -> reads.get(index);
            clients.add(pool.submit(() -> client(server, nextClient++, readBack, reads.size(), 1, new Random(0), reply -> { }, crashed)));
            clients.getFirst().get();
            long seed = random.nextLong();
            for (int i = 0; i < count; i++) {
                int client = nextClient++;
                int atOnce = count > 1 && i < 2 ? MOST_AT_ONCE : 1;
                clients.add(pool.submit(() -> client(server, client, load, commands / count, atOnce, new Random(seed + client), reply -> {
                    int n = received.incrementAndGet();
                    if (n == events.failSyncAfter()) {
                        now.failNextSync();
                    }
                    if (events.tableFirst() ? n >= events.crashAfter() && crashed.isEmpty() && now.stage().logInfo().tables() > 0 : n == events.crashAfter()) {
                        crashed.add(now.afterProcessCrash());
                    }
                    if ((sinceFailure.get() > 0 || History.tellsOfAFailure(reply)) && sinceFailure.incrementAndGet() == events.crashAfterFailure()) {
                        crashed.add(now.afterProcessCrash());
                    }
                }, crashed)));
            }
            for (Future<Sent> client : clients) {
                try {
                    client.get();
                } catch (ExecutionException e) {
                    if (!fatals.isEmpty()) {
                        throw new AssertionError(name + ": the server ended by itself: " + fatals, e);
                    }
                    throw e;
                }
            }
        } finally {
            server.close();
        }
        assertEquals(List.of(), fatals, name);
        finish(now, fromSeq, clients, names, replies, crashed.isEmpty() ? null : crashed.getFirst());
        return crashed.isEmpty() ? null : crashed.getFirst();
    }

    private interface OnReply {
        void accept(Result reply);
    }

    /** One client: it sends the next commands when it has all replies, and stops after a crash. */
    private Sent client(StrataServer server, int client, Load load, int commands, int atOnce, Random random, OnReply onReply,
            List<?> crashed) throws IOException {
        Sent sent = new Sent(client);
        try (RespClient c = new RespClient(server.address())) {
            c.send("ECHO", Integer.toString(client));
            c.read();
            while (sent.entries.size() < commands && crashed.isEmpty()) {
                String[][] batch = new String[Math.min(commands - sent.entries.size(), 1 + random.nextInt(atOnce))][];
                for (int i = 0; i < batch.length; i++) {
                    batch[i] = load.command(random, client, sent.entries.size() + i);
                }
                long at = System.nanoTime() - began;
                c.send(batch);
                for (String[] command : batch) {
                    Result reply = HistoryChecker.toResult(c.read());
                    sent.entries.add(new Entry(client, sent.entries.size(), Stream.of(command).map(a -> a.getBytes(StandardCharsets.US_ASCII)).toList(),
                            Outcome.OK, 0, 0, 0, at, System.nanoTime() - began, reply)); // the server's part follows in finish()
                    onReply.accept(reply);
                }
            }
        }
        return sent;
    }

    /** Joins what the clients and the server know, and checks the replies once for all power failures (ADR-005, section 5). */
    private void finish(PowerLossMachine now, long fromSeq, List<Future<Sent>> clients, Map<Long, Integer> names,
            Map<Long, List<Reply>> replies, PowerLossMachine.Crashed crashed) throws Exception {
        Map<Integer, List<Reply>> byClient = new HashMap<>();
        names.forEach((id, client) -> byClient.put(client, replies.get(id)));
        List<Entry> entries = new ArrayList<>();
        for (Future<Sent> client : clients) {
            Sent sent = client.get();
            for (Entry e : sent.entries) {
                Reply r = byClient.get(sent.client).get(e.index());
                assertEquals(r.result(), e.reply(), name + ": what the server wrote is what the client read");
                entries.add(new Entry(e.client(), e.index(), e.args(), Outcome.of(e.command(), e.reply()), r.seq(), r.position(), r.time(),
                        e.sent(), e.received(), e.reply()));
            }
        }
        tally = tally.plus(Tally.of(now.flushed(crashed == null ? now.calls() : crashed.calls())));
        long failedFrom = History.failedFrom(entries);
        Start start = new Start(setting.level(), setting.limit(), fromSeq, entries, new End(How.STOP, 0, failedFrom, failedFrom != 0, 0));
        starts.add(start);
        assertTrue(checker.run(start) && checker.problems().isEmpty(), () -> name + ": wrong replies: " + checker.problems()
                + save(new End(How.STOP, 0, failedFrom, failedFrom != 0, 0), null));
        for (Entry e : entries) {
            relied.put(new Released(e.client(), e.index()), new Reliance(checker.needWith(Need.NOTHING, e.op()).seq(), e));
        }
        tally = tally.plus(new Tally(0, entries.size(), checker.lastSeq() - fromSeq, 0, 0, 0, 0, 0, 0, 0));
    }

    // ---- crashes

    /** Follows the notes up to a crash: what had been promised, and what was committed. */
    private final class Promised {
        private Reliance need = neededBefore;
        private long committed = committedBefore;
        /** The seq at which the last start failed, or 0. */
        private long failed;
        private int read;

        private void through(List<Object> notes) {
            for (; read < notes.size(); read++) {
                switch (notes.get(read)) {
                    case Began b -> {
                        committed = Math.max(committed, b.lastSeq());
                        failed = 0;
                    }
                    case Failed f -> failed = f.seq();
                    case Committed c -> committed = Math.max(committed, c.seq());
                    case Released r -> {
                        Reliance told = relied.getOrDefault(r, Reliance.NOTHING);
                        need = told.seq() > need.seq() ? told : need;
                    }
                    default -> throw new AssertionError(notes.get(read));
                }
            }
        }

        private Crash crash(How how) {
            return new Crash(how, setting.level(), setting.limit(), need.need(), committed, failed != 0, machine::bytes);
        }

        private End end(How how, long lost) {
            return new End(how, committed, failed, failed != 0, lost);
        }
    }

    private interface Restart {
        PowerLossMachine start() throws IOException;
    }

    /** R5: a start never refuses after a crash. */
    private PowerLossMachine started(Restart restart, String after) {
        try {
            return restart.start();
        } catch (IOException e) {
            throw new AssertionError(name + ": start refused: " + after + save(starts.getLast().end(), null), e);
        }
    }

    /** See {@link PowerLossMachine#failSyncAfterTheNextManifest}. */
    void failSyncAfterTheNextManifest() {
        machine.failSyncAfterTheNextManifest();
    }

    /** The process dies between the rename of a manifest and its sync, somewhere in the last start; the server starts again. */
    void restartAfterARename() throws IOException {
        restart(machine.killedAfterARename(random).orElseThrow(() -> new AssertionError(name + ": no manifest was replaced")));
    }

    /** The server starts again after a process crash. */
    void restart(PowerLossMachine.Crashed crashed) throws IOException {
        Promised promised = new Promised();
        promised.through(crashed.notes());
        PowerLossMachine next = started(crashed::restart, "after a process crash");
        long seq = next.state().lastSeq();
        List<Problem> broken = checker.afterCrash(promised.crash(How.KILL), new Found(null, new State(seq, null)));
        assertEquals(List.of(), broken, name + ": after a process crash");
        TablesAlone tables = crashed.tables();
        assertEquals(List.of(), checker.afterCrash(tables(tables), promised.committed, seq), name + ": the tables after a process crash");
        endLastStart(promised.end(How.KILL, 0).withCheckpoint(tables.checkpoint()), released(crashed.notes()));
        checker.restartAt(seq);
        machine = next;
        startsOnDisk++;
        clock.back(random.nextInt(200)); // the machine's clock may go back; the server's time must not
    }

    /** The machine loses its power at a random place since the last start, and starts again with one of the states that can leave. */
    void losePower() throws IOException {
        int first = machine.callsAtStart();
        Cut cut = machine.cutAt(first + random.nextInt(machine.calls() - first + 1));
        Promised promised = new Promised();
        promised.through(cut.notes());
        List<LeftOver> states = cut.usual(random);
        LeftOver left = states.get(random.nextInt(states.size()));
        PowerLossMachine next = started(left::restart, left.what());
        long seq = next.state().lastSeq();
        List<Problem> broken = checker.afterCrash(promised.crash(How.POWER), new Found(null, new State(seq, null)));
        assertEquals(List.of(), broken, name + ": " + left.what());
        TablesAlone tables = left.tables();
        assertEquals(List.of(), checker.afterCrash(tables(tables), promised.committed, seq), name + ": the tables: " + left.what());
        long lost = seq < promised.committed ? machine.bytes(seq, promised.committed) : 0;
        endLastStart(promised.end(How.POWER, lost).withCheckpoint(tables.checkpoint()), released(cut.notes()));
        checker.restartAt(seq);
        neededBefore = promised.need.seq() > seq ? new Reliance(seq, promised.need.entry()) : promised.need;
        committedBefore = seq;
        machine = next;
        startsOnDisk = 1;
        clock.back(random.nextInt(200));
    }

    private static Set<Object> released(List<Object> notes) {
        return new HashSet<>(notes);
    }

    /** The last start as it was at its crash: what was not released before it is uncertain. */
    private void endLastStart(End end, Set<Object> released) {
        starts.set(starts.size() - 1, asOf(starts.getLast(), end, released));
    }

    private static Start asOf(Start start, End end, Set<Object> released) {
        List<Entry> entries = start.entries().stream().map(e -> released.contains(new Released(e.client(), e.index())) ? e
                : new Entry(e.client(), e.index(), e.args(), Outcome.UNCERTAIN, e.seq(), e.position(), e.time(), e.sent(), Entry.UNKNOWN, null)).toList();
        return new Start(start.level(), start.limit(), start.fromSeq(), entries, end);
    }

    /** A power failure at every place of the disk's record, and the states it can leave: all of them, or the usual ones. */
    void failEverywhere() {
        failEverywhere(true);
    }

    /** @param allStates false: the usual states also where there are few */
    void failEverywhere(boolean allStates) {
        Promised promised = new Promised();
        Tally[] seen = {new Tally(1, 0, 0, 0, 0, 0, 0, 0, 0, 0)};
        machine.forEachCut(cut -> {
            if (moreStates <= 0) {
                return;
            }
            promised.through(cut.notes());
            Crash crash = promised.crash(How.POWER);
            int pieces = cut.loosePieces();
            Consumer check = left -> seen[0] = seen[0].plus(judge(cut, crash, promised, left, false));
            if (allStates && pieces <= ALL_STATES) {
                cut.all(check::accept);
            } else {
                cut.usual(random).forEach(check::accept);
            }
            cut.torn(random).ifPresent(check::accept); // few of the usual states have a torn sector, and none of all states
            LeftOver harmed = seen[0].cuts() % HARMED_EVERY == 0 ? cut.harmed(random).orElse(null) : null;
            if (harmed != null) {
                judge(cut, crash, promised, harmed, true);
            }
            seen[0] = seen[0].plus(new Tally(0, 0, 0, 1, pieces > 1 ? 1 : 0, pieces, 0, harmed == null ? 0 : 1, 0, 0));
        });
        tally = tally.plus(seen[0]);
    }

    /** A power failure that keeps nothing unsynced, at every {@code each}th place: for runs with much data. */
    void loseEverythingUnsynced(int each) {
        Promised promised = new Promised();
        int[] place = {0};
        Tally[] seen = {new Tally(1, 0, 0, 0, 0, 0, 0, 0, 0, 0)};
        machine.forEachCut(cut -> {
            promised.through(cut.notes());
            if (place[0]++ % each == 0) {
                int pieces = cut.loosePieces();
                seen[0] = seen[0].plus(judge(cut, promised.crash(How.POWER), promised, cut.nothingKept(), false))
                        .plus(new Tally(0, 0, 0, 1, pieces > 1 ? 1 : 0, pieces, 0, 0, 0, 0));
            }
        });
        tally = tally.plus(seen[0]);
    }

    private interface Consumer {
        void accept(LeftOver left);
    }

    /**
     * @param harmed only a wrong state counts: no guarantee covers synced bytes that a drive destroyed
     * @return the state and what it lost
     */
    private Tally judge(Cut cut, Crash crash, Promised promised, LeftOver left, boolean harmed) {
        if (!problems.isEmpty() && moreStates-- <= 0) {
            return Tally.NONE;
        }
        Recovered recovered = left.recover();
        boolean refused = recovered.refused() != null;
        List<Problem> found = new ArrayList<>(checker.afterCrash(crash, found(recovered)));
        if (!harmed || !refused) {
            found.addAll(checker.afterCrash(tables(recovered.tables()), crash.committed(), refused ? Long.MAX_VALUE : recovered.lastSeq()));
        }
        for (Problem problem : found) {
            if (!harmed || problem.broken() == Broken.PREFIX || problem.broken() == Broken.TABLES) {
                List<String> same = problems.computeIfAbsent(problem.broken(), b -> new ArrayList<>());
                if (problems.values().stream().allMatch(List::isEmpty)) {
                    same.add(problem + ". " + left.what() + ". " + name + save(promised.end(How.POWER, 0), new Failure(cut, crash, left, recovered, problem)));
                } else if (same.size() < 5) {
                    same.add(problem + ". " + left.what());
                }
            }
        }
        long lost = !refused && recovered.lastSeq() < crash.committed() ? crash.bytes().applyAsLong(recovered.lastSeq(), crash.committed()) : 0;
        return Tally.of(left, recovered.tables().checkpoint() > 0 ? 1 : 0).plus(new Tally(0, 0, 0, 0, 0, 0, 0, 0, lost, 0));
    }

    /** For the checker. */
    static Tables tables(TablesAlone tables) {
        return new Tables(tables.unreadable(), new State(tables.checkpoint(), state(tables.contents())), tables.clockFloor());
    }

    private static Found found(Recovered recovered) {
        if (recovered.refused() != null) {
            return new Found(recovered.refused(), null);
        }
        return new Found(null, new State(recovered.lastSeq(), state(recovered.contents())), recovered.time());
    }

    private static Map<Key, KeyState> state(List<PowerLossMachine.Content> contents) {
        Map<Key, KeyState> state = new HashMap<>();
        contents.forEach(c -> state.put(c.key(), new KeyState(c.string(), c.list(), c.hash(), c.at())));
        return state;
    }

    // ---- at the end

    /** All starts as one history, written to a file and read again, with nothing after the last one. */
    void checkWhole() throws IOException {
        History whole = HistoryFile.parse(HistoryFile.text(new History(starts)));
        List<String> wrong = HistoryChecker.check(whole);
        if (!wrong.isEmpty()) {
            throw new AssertionError(name + ": all starts as one history: " + wrong + save(starts.getLast().end(), null));
        }
    }

    private record Failure(Cut cut, Crash crash, LeftOver left, Recovered recovered, Problem problem) {
    }

    /** Keeps what is needed to look at a failure; returns where. */
    private String save(End end, Failure failure) {
        try {
            Files.createDirectories(directory);
            List<Start> until = new ArrayList<>(starts);
            if (failure != null) {
                Set<Object> released = released(failure.cut().notes());
                for (int i = starts.size() - startsOnDisk; i < starts.size(); i++) {
                    until.set(i, asOf(starts.get(i), i == starts.size() - 1 ? end : starts.get(i).end(), released));
                }
                List<String> text = new ArrayList<>(List.of(name, "", failure.problem().text(), "", "The last thing a client was told and relied on: "
                        + failure.crash().need().op(), "", "The last calls to the disk before the power failure:"));
                text.addAll(failure.cut().lastCalls(CALLS_SHOWN).stream().map(line -> "  " + line).toList());
                text.addAll(List.of("", "What the power failure left:", "  " + failure.left().what(), "", "What the server found:"));
                Recovered found = failure.recovered();
                text.add("  " + (found.refused() != null ? "it refused to start: " + found.refused()
                        : "last seq " + found.lastSeq() + ": " + new State(found.lastSeq(), state(found.contents())).text()));
                Files.write(directory.resolve("failure.txt"), text);
                failure.left().save(directory.resolve("disk"));
            }
            HistoryFile.write(new History(until), directory.resolve("history.txt"));
            return ". Kept in " + directory.toAbsolutePath();
        } catch (IOException e) {
            return ". It could not be kept: " + e;
        }
    }
}
