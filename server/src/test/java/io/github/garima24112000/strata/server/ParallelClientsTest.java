package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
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
 * reply each client received is checked against the history rebuilt from seq and position
 * ({@link HistoryChecker}). A new seed each run; a failure prints it.
 */
class ParallelClientsTest {
    private static final int CLIENTS = 8;
    private static final int COMMANDS = 400;
    private static final String[] KEYS = {"a", "b", "c", "d", "e"};

    /** Everything one connection's writer took, in order. */
    private final Map<Long, List<Object[]>> byConnection = new ConcurrentHashMap<>();

    @Test
    void repliesMatchTheHistoryRebuiltFromSeqAndPosition() throws Exception {
        long seed = new Random().nextLong();
        String context = "seed " + seed;
        ReplyObserver observer = (id, command, reply) ->
                byConnection.computeIfAbsent(id, x -> new ArrayList<>()).add(new Object[] {command, reply});
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused(), observer)) {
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
            // The controller: random commits while clients run; one failure half-way.
            Random random = new Random(seed);
            boolean failed = false;
            while (!clients.stream().allMatch(Future::isDone)) {
                long reported = t.stage.highestReported();
                if (!t.stage.awaitSubmitted(reported + 1, java.time.Duration.ofMillis(20))) {
                    continue;
                }
                if (!failed && progress.get() >= CLIENTS * COMMANDS / 2) {
                    t.stage.failNow();
                    failed = true;
                } else if (!failed) {
                    long submitted = t.stage.highestSubmitted();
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
            List<String> problems = HistoryChecker.check(ops, failure);
            assertEquals(List.of(), problems, context);
            long ok = ops.stream().filter(o -> o.seq() != 0 && o.seq() < failure).count();
            long uncertain = ops.stream().filter(o -> o.seq() >= failure).count();
            long rejected = ops.stream().filter(o -> o.received() instanceof Result.Err e && e.text().startsWith("READONLY")).count();
            assertTrue(ok > 0 && rejected > 0, context + ": committed " + ok + ", uncertain " + uncertain + ", rejected " + rejected);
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

    private static String[] randomCommand(Random r, int client, int i) {
        String k = KEYS[r.nextInt(KEYS.length)];
        return switch (r.nextInt(6)) {
            case 0, 1 -> new String[] {"SET", k, client + "." + i};
            case 2 -> new String[] {"GET", k};
            case 3 -> new String[] {"DEL", k, KEYS[r.nextInt(KEYS.length)]};
            case 4 -> new String[] {"EXISTS", k, KEYS[r.nextInt(KEYS.length)], k};
            default -> new String[] {"PING"};
        };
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
            ops.add(new Op(client, i, command, received, reply.seq(), reply.position()));
        }
        return ops;
    }
}
