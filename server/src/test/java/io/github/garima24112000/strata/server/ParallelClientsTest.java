package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.CommitRecord;
import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Effect;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.ListHeader;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Parallel clients over sockets, commits released at random, one failure part-way. Afterwards every
 * reply each client received is checked against the history rebuilt from seq, position and time
 * ({@link HistoryChecker}). A new seed each run; a failure prints it.
 *
 * <p>Time (ADR-009): the executor's clock is frozen and moves 1 ms on every reading, so keys set with
 * short times expire during the run, counted in commands rather than real time; the controller also
 * moves it back now and then, which the floor must absorb. Expiry commands are in the mix, and so
 * are counters (on integer values, values near either end of 64 bits, and values that are not
 * integers), MGET and MSET (ADR-009, section 11), and the list and hash commands on the same keys, so
 * types collide, DBSIZE and INFO (ADR-010, sections 7 and 10).
 *
 * <p>Where the failure falls is chosen, not random. In one run it is an {@code MSET}: at the failure point the
 * controller sends one of every key on its own connection, and fails the stage at that {@code MSET}'s seq,
 * so readers that saw any of its keys must get {@code -UNCERTAIN} and later reads must see none of it. In the
 * other it is a client's own pop that leaves elements behind: nobody may receive what it popped, and later
 * reads must still find it in the list.
 */
class ParallelClientsTest {
    private static final int CLIENTS = 8;
    private static final int COMMANDS = 1_600; // enough for every kind of command to take effect (journal, step 5.5)
    static final String[] KEYS = {"a", "b", "c", "d", "e"};

    /** Everything one connection's writer took, in order. */
    private final Map<Long, List<Object[]>> byConnection = new ConcurrentHashMap<>();

    @Test
    void repliesMatchTheHistoryRebuiltFromSeqAndPosition() throws Exception {
        run(false);
    }

    /** ADR-010, section 10: the same run, with the failure inside a pop. */
    @Test
    void repliesMatchTheHistoryWhenTheFailureIsInsideAPop() throws Exception {
        run(true);
    }

    private void run(boolean failInsideAPop) throws Exception {
        long seed = new Random().nextLong();
        String context = "seed " + seed;
        ReplyObserver observer = (id, command, reply) ->
                byConnection.computeIfAbsent(id, x -> new ArrayList<>()).add(new Object[] {command, reply});
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused(), observer)) {
            t.clock.freeze();
            t.clock.tickPerReading(true);
            AtomicInteger progress = new AtomicInteger();
            List<Future<List<Object[]>>> clients = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                int client = i;
                Random random = new Random(seed + client);
                RespClient c = t.client();
                clients.add(pool.submit(() -> {
                    try {
                        return runClient(client, c, random, progress);
                    } catch (Exception e) {
                        throw new AssertionError(context + ": client " + client + " failed (" + e + "); stage: "
                                + t.stage.status() + "; credits: " + t.server.creditSnapshot() + "; held: "
                                + t.server.connections().stream().map(x -> x.id + "=" + x.credits.snapshot()).toList(), e);
                    }
                }));
            }
            // The controller: random commits while clients run; one failure half-way, at its own MSET.
            Random random = new Random(seed);
            boolean failed = false;
            RespClient controller = t.client();
            controller.send("ECHO", "client-" + CLIENTS);
            List<Object[]> controllerSent = new ArrayList<>();
            controllerSent.add(new Object[] {new String[] {"ECHO", "client-" + CLIENTS}, controller.read()});
            String[] failingMset = new String[1 + 2 * KEYS.length];
            failingMset[0] = "MSET";
            for (int k = 0; k < KEYS.length; k++) {
                failingMset[1 + 2 * k] = KEYS[k];
                failingMset[2 + 2 * k] = "failing." + k;
            }
            while (!clients.stream().allMatch(Future::isDone)) {
                long reported = t.stage.highestReported();
                if (!t.stage.awaitSubmitted(reported + 1, java.time.Duration.ofMillis(20))) {
                    continue;
                }
                if (random.nextInt(10) == 0) {
                    t.clock.back(random.nextInt(100)); // the floor holds the executor's time
                }
                boolean failNow = !failed && progress.get() >= CLIENTS * COMMANDS / 2;
                // Read before the search, and the most that is released below: no pop is committed unseen.
                long submitted = t.stage.highestSubmitted();
                long pop = failNow && failInsideAPop ? pendingPop(t.stage, reported) : 0;
                if (pop != 0) {
                    t.stage.failAt(pop);
                    t.stage.releaseThrough(pop); // commits everything before it, then fails from it
                    failed = true;
                } else if (failNow && !failInsideAPop) {
                    controller.send(failingMset);
                    long seq = 0;
                    while (seq == 0) {
                        // The highest seq first, then the search: a record submitted in between is
                        // found by the wait at once, never waited for (the stage is paused, so no
                        // other submission may come).
                        long highest = t.stage.highestSubmitted();
                        seq = seqOf(t.stage, "failing.0");
                        if (seq == 0) {
                            assertTrue(t.stage.awaitSubmitted(highest + 1, TestServer.LIMIT),
                                    context + ": the controller's MSET was submitted");
                        }
                    }
                    t.stage.failAt(seq);
                    t.stage.releaseThrough(seq); // commits everything before it, then fails from it
                    controllerSent.add(new Object[] {failingMset, controller.read()});
                    failed = true;
                } else if (!failed) {
                    t.stage.releaseThrough(reported + 1 + random.nextLong(submitted - reported));
                }
            }
            long failure = t.stage.failedFrom();
            assertTrue(failure > 0, context + ": the failure happened");

            List<Op> ops = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                List<Object[]> sent = clients.get(i).get(TestServer.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
                ops.addAll(collect(i, sent, context));
            }
            List<Op> controllerOps = collect(CLIENTS, controllerSent, context);
            if (failInsideAPop) {
                Op failedOp = ops.stream().filter(o -> o.seq() == failure).findFirst().orElseThrow();
                assertTrue(failedOp.command() instanceof Command.Pop, context + ": the stage failed at a pop: " + failedOp);
                assertTrue(failedOp.received() instanceof Result.Err e && e.text().startsWith("UNCERTAIN"),
                        context + ": the failed pop's client was not given an element: " + failedOp);
            } else {
                assertEquals(failure, controllerOps.get(0).seq(), context + ": the stage failed at the controller's MSET");
            }
            ops.addAll(controllerOps);
            List<String> problems = HistoryChecker.check(ops, failure);
            assertEquals(List.of(), problems, context);
            long ok = ops.stream().filter(o -> o.seq() != 0 && o.seq() < failure).count();
            long uncertain = ops.stream().filter(o -> o.seq() >= failure).count();
            long rejected = ops.stream().filter(o -> o.received() instanceof Result.Err e && e.text().startsWith("READONLY")).count();
            assertTrue(ok > 0 && rejected > 0, context + ": committed " + ok + ", uncertain " + uncertain + ", rejected " + rejected);
            long ttlsSeen = ops.stream().filter(o -> o.command() instanceof Command.Ttl
                    && o.received() instanceof Result.Int n && n.value() >= 0).count();
            long expiresApplied = ops.stream().filter(o -> o.command() instanceof Command.Expire && o.seq() != 0).count();
            assertTrue(ttlsSeen > 0 && expiresApplied > 0, context + ": the run saw keys with an expiry (TTL replies "
                    + ttlsSeen + ", EXPIRE writes " + expiresApplied + ")");
            long counted = ops.stream().filter(o -> o.command() instanceof Command.Incr && o.seq() != 0).count();
            long counterErrors = ops.stream().filter(o -> o.command() instanceof Command.Incr
                    && o.received() instanceof Result.Err e && e.text().startsWith("ERR")).count();
            long mgets = ops.stream().filter(o -> o.command() instanceof Command.Mget && o.received() instanceof Result.Array).count();
            long msets = ops.stream().filter(o -> o.command() instanceof Command.Mset && o.seq() != 0).count();
            assertTrue(msets > 1, context + ": the run saw MSETs that wrote (" + msets + ")");
            assertTrue(counted > 0 && counterErrors > 0 && mgets > 0, context + ": the run saw counters that wrote ("
                    + counted + "), counters that failed (" + counterErrors + ") and MGET replies (" + mgets + ")");
            long pushes = ops.stream().filter(o -> o.command() instanceof Command.Push && o.received() instanceof Result.Int).count();
            long pops = ops.stream().filter(o -> o.command() instanceof Command.Pop && o.seq() != 0 && o.seq() < failure).count();
            long ranges = ops.stream().filter(o -> o.command() instanceof Command.ListRange
                    && o.received() instanceof Result.Array a && a.size() > 0).count();
            long wrongTypes = ops.stream().filter(o -> HistoryChecker.WRONG_TYPE.equals(o.received())).count();
            assertTrue(pushes > 0 && pops > 0 && ranges > 0 && wrongTypes > 0, context + ": the run saw pushes (" + pushes
                    + "), pops that removed elements (" + pops + "), LRANGEs with elements (" + ranges + ") and WRONGTYPE ("
                    + wrongTypes + ")");
            long hsets = ops.stream().filter(o -> o.command() instanceof Command.HashSet && o.seq() != 0 && o.seq() < failure).count();
            long hdels = ops.stream().filter(o -> o.command() instanceof Command.HashDelete && o.seq() != 0 && o.seq() < failure).count();
            long whole = ops.stream().filter(o -> o.command() instanceof Command.HashGetAll
                    && o.received() instanceof Result.Array a && a.size() > 0).count();
            long sizes = ops.stream().filter(o -> o.command() instanceof Command.DbSize && o.received() instanceof Result.Int).count();
            long infosWithPending = ops.stream().filter(o -> o.command() instanceof Command.Info && o.received() instanceof Result.Bulk b
                    && !new String(b.value(), java.nio.charset.StandardCharsets.UTF_8).contains("pending_writes:0\r\n")).count();
            assertTrue(sizes > 0 && infosWithPending > 0, context + ": the run saw DBSIZE replies (" + sizes
                    + ") and INFOs with writes pending (" + infosWithPending + ")");
            assertTrue(hsets > 0 && hdels > 0 && whole > 0, context + ": the run saw HSETs (" + hsets
                    + "), HDELs that removed fields (" + hdels + ") and HGETALLs with fields (" + whole + ")");
        } finally {
            pool.shutdownNow();
        }
    }

    /** Sends batches of random commands, reading each batch's replies; returns [command, reply] pairs. */
    private static List<Object[]> runClient(int client, RespClient c, Random random, AtomicInteger progress) throws Exception {
        List<Object[]> done = new ArrayList<>();
        List<String[]> all = new ArrayList<>();
        all.add(new String[] {"ECHO", "client-" + client}); // names the connection for the observer
        for (int i = 0; i < COMMANDS; i++) {
            all.add(randomCommand(random, client, i));
        }
        int next = 0;
        while (next < all.size()) {
            int n = Math.min(all.size() - next, 1 + random.nextInt(20));
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            for (int i = 0; i < n; i++) {
                batch.write(RespClient.command(all.get(next + i)));
            }
            c.sendRaw(batch.toByteArray());
            for (int i = 0; i < n; i++) {
                done.add(new Object[] {all.get(next + i), c.read()});
                progress.incrementAndGet();
            }
            next += n;
        }
        return done;
    }

    /** Also the load of {@link CrashHarnessTest}. {@code client} and {@code i} make every value unique. */
    static String[] randomCommand(Random r, int client, int i) {
        String k = KEYS[r.nextInt(KEYS.length)];
        String v = client + "." + i;
        return switch (r.nextInt(39)) {
            case 0, 1 -> new String[] {"SET", k, v};
            case 2 -> setWithOptions(r, k, v);
            case 3, 4 -> new String[] {"GET", k};
            case 5 -> new String[] {"DEL", k, KEYS[r.nextInt(KEYS.length)]};
            case 6 -> new String[] {"EXISTS", k, KEYS[r.nextInt(KEYS.length)], k};
            case 7 -> r.nextBoolean() ? new String[] {"PEXPIRE", k, Integer.toString(r.nextInt(400) - 20)}
                    : new String[] {"EXPIRE", k, Integer.toString(r.nextInt(3) - 1)};
            case 8 -> new String[] {r.nextBoolean() ? "TTL" : "PTTL", k};
            case 9 -> new String[] {"PERSIST", k};
            case 10 -> new String[] {"SET", k, switch (r.nextInt(4)) {
                case 0 -> Long.toString(Long.MAX_VALUE - r.nextInt(3));
                case 1 -> Long.toString(Long.MIN_VALUE + r.nextInt(3));
                default -> Integer.toString(r.nextInt(201) - 100);
            }};
            case 11 -> switch (r.nextInt(3)) {
                case 0 -> new String[] {"INCR", k};
                case 1 -> new String[] {"DECR", k};
                default -> new String[] {"INCRBY", k, Long.toString(r.nextInt(5) == 0
                        ? (r.nextBoolean() ? Long.MAX_VALUE : Long.MIN_VALUE) : r.nextInt(201) - 100)};
            };
            case 12, 13 -> {
                String[] mget = new String[2 + r.nextInt(4)];
                mget[0] = "MGET";
                for (int j = 1; j < mget.length; j++) {
                    mget[j] = KEYS[r.nextInt(KEYS.length)];
                }
                yield mget;
            }
            case 14 -> {
                String[] mset = new String[1 + 2 * (1 + r.nextInt(4))]; // a key may be named twice
                mset[0] = "MSET";
                for (int j = 1; j < mset.length; j += 2) {
                    mset[j] = KEYS[r.nextInt(KEYS.length)];
                    mset[j + 1] = v + "." + j;
                }
                yield mset;
            }
            case 15, 16, 17 -> { // every element is unique in the history
                String[] push = new String[2 + 1 + r.nextInt(3)];
                push[0] = r.nextBoolean() ? "LPUSH" : "RPUSH";
                push[1] = k;
                for (int j = 2; j < push.length; j++) {
                    push[j] = v + ".e" + j;
                }
                yield push;
            }
            case 18, 19, 20 -> {
                String name = r.nextBoolean() ? "LPOP" : "RPOP";
                yield r.nextBoolean() ? new String[] {name, k} : new String[] {name, k, Integer.toString(r.nextInt(4))};
            }
            case 21, 22, 23 -> r.nextBoolean() ? new String[] {"LRANGE", k, "0", "-1"}
                    : new String[] {"LRANGE", k, Integer.toString(r.nextInt(9) - 4), Integer.toString(r.nextInt(9) - 4)};
            case 24 -> new String[] {"LLEN", k};
            case 25, 26, 27, 28 -> { // four field names, so fields are overwritten, repeated and removed
                String[] hset = new String[2 + 2 * (1 + r.nextInt(3))];
                hset[0] = "HSET";
                hset[1] = k;
                for (int j = 2; j < hset.length; j += 2) {
                    hset[j] = "f" + r.nextInt(4);
                    hset[j + 1] = v + ".h" + j;
                }
                yield hset;
            }
            case 29, 30 -> {
                String[] hdel = new String[2 + 1 + r.nextInt(4)];
                hdel[0] = "HDEL";
                hdel[1] = k;
                for (int j = 2; j < hdel.length; j++) {
                    hdel[j] = "f" + r.nextInt(4);
                }
                yield hdel;
            }
            case 31, 32 -> new String[] {"HGETALL", k};
            case 33 -> new String[] {"HGET", k, "f" + r.nextInt(4)};
            case 34 -> new String[] {"HLEN", k};
            case 35, 36 -> new String[] {"DBSIZE"};
            case 37 -> new String[] {"INFO"};
            default -> new String[] {"PING"};
        };
    }

    /**
     * The seq of the first submitted record after {@code reported} that is a pop which leaves elements, or 0.
     * Such a pop writes only the header, as {@code EXPIRE} and {@code PERSIST} do, but it alone moves an end of the
     * same list (ADR-010, section 1).
     */
    private static long pendingPop(ControllableCommitStage stage, long reported) {
        Map<Key, ListHeader> last = new HashMap<>();
        for (CommitRecord r : stage.submittedRecords()) {
            for (Effect e : r.effects()) {
                if (e instanceof Effect.ListWrite w) {
                    ListHeader before = last.put(w.key(), w.header());
                    if (r.seq() > reported && w.elements().length == 0 && before != null
                            && before.generation() == w.header().generation() && before.length() > w.header().length()) {
                        return r.seq();
                    }
                }
            }
        }
        return 0;
    }

    /** The seq of the submitted record that puts {@code value}, or 0. */
    private static long seqOf(ControllableCommitStage stage, String value) {
        for (CommitRecord r : stage.submittedRecords()) {
            for (Effect e : r.effects()) {
                if (e instanceof Effect.Put p
                        && java.util.Arrays.equals(p.value(), value.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                    return r.seq();
                }
            }
        }
        return 0;
    }

    /** {@code SET} with NX or XX or neither, and PX (a few hundred ms, so it expires during the run) or EX or neither. */
    private static String[] setWithOptions(Random r, String k, String v) {
        List<String> args = new ArrayList<>(List.of("SET", k, v));
        switch (r.nextInt(3)) {
            case 0 -> args.add("NX");
            case 1 -> args.add("XX");
            default -> { }
        }
        switch (r.nextInt(3)) {
            case 0 -> args.addAll(List.of("PX", Integer.toString(1 + r.nextInt(300))));
            case 1 -> args.addAll(List.of("EX", "1"));
            default -> { }
        }
        if (args.size() == 6 && r.nextBoolean()) { // both a condition and a time
            args.add(args.remove(3)); // option order does not matter
        }
        return args.toArray(String[]::new);
    }

    /** Pairs one client's commands and received replies with the server's seq and position for each. */
    private List<Op> collect(int client, List<Object[]> sent, String context) {
        List<Object[]> server = null;
        for (List<Object[]> l : byConnection.values()) {
            if (!l.isEmpty() && l.get(0)[0] instanceof Command.Echo e
                    && new String(e.message(), java.nio.charset.StandardCharsets.US_ASCII).equals("client-" + client)) {
                server = l;
            }
        }
        assertTrue(server != null, context + ": connection of client " + client);
        assertEquals(sent.size(), server.size(), context + ": replies of client " + client);
        List<Op> ops = new ArrayList<>();
        for (int i = 1; i < sent.size(); i++) {
            String[] args = (String[]) sent.get(i)[0];
            List<RespValue> parts = new ArrayList<>();
            for (String a : args) {
                parts.add(BulkString.ofAscii(a));
            }
            Command command = CommandCodec.decode(ArrayValue.of(parts));
            Reply reply = (Reply) server.get(i)[1];
            Result received = HistoryChecker.toResult((RespValue) sent.get(i)[1]);
            assertEquals(reply.result(), received, context + ": what the server wrote is what client " + client + " read");
            ops.add(new Op(client, i, command, received, reply.seq(), reply.position(), reply.time()));
        }
        return ops;
    }
}
