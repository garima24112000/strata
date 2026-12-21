package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Result;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 7 over sockets, on both connection layers (planted E19 and E19L): 4 writer
 * connections send {@code MSET}s of whole key groups (every value the writer's own id for that
 * {@code MSET}) while 4 reader connections send {@code MGET}s of a group's keys in a random order,
 * 5,000 operations each, pipelined 8 at a time. The stage commits each batch after 1 ms and fails
 * once, at a random seq. Every {@code MGET} reply must hold one id for all its keys (all nil before
 * the group's first write), or be an error; every {@code MSET} reply is {@code +OK} or the failure's
 * error. Bounded by operation counts; a new seed each run, printed on failure.
 *
 * <p>The 1 ms delay only spreads commits out so that reads find pending {@code MSET}s; no outcome
 * depends on it.
 */
class MsetConcurrentReadersSocketTest {
    private static final int WRITERS = 4;
    private static final int READERS = 4;
    private static final int OPERATIONS = 5_000;
    private static final int WINDOW = 8;
    private static final int GROUPS = 4;

    @Test
    void everyMgetSeesOneMset() throws Exception {
        long seed = new Random().nextLong();
        String context = "seed " + seed;
        Random random = new Random(seed);
        List<List<String>> groups = new ArrayList<>();
        for (int g = 0; g < GROUPS; g++) {
            int size = 2 + random.nextInt(9);
            List<String> keys = new ArrayList<>();
            for (int k = 0; k < size; k++) {
                keys.add("g" + g + ":" + k);
            }
            groups.add(keys);
        }
        // Every seq is an MSET's (readers do not write): fail somewhere in the first three quarters of them.
        long failAt = 1 + random.nextInt(WRITERS * OPERATIONS * 3 / 4);
        ControllableCommitStage stage = ControllableCommitStage.running();
        stage.delay(Duration.ofMillis(1));
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try (TestServer t = new TestServer(ServerConfig.defaults(), stage)) {
            stage.failAt(failAt);
            AtomicInteger mixed = new AtomicInteger();
            List<Future<int[]>> clients = new ArrayList<>();
            for (int w = 0; w < WRITERS; w++) {
                int writer = w;
                Random r = new Random(seed + 1 + w);
                RespClient c = t.client();
                clients.add(pool.submit(() -> runWriter(writer, c, r, groups, context)));
            }
            List<String> problems = Collections.synchronizedList(new ArrayList<>());
            for (int i = 0; i < READERS; i++) {
                Random r = new Random(seed + 100 + i);
                RespClient c = t.client();
                clients.add(pool.submit(() -> runReader(c, r, groups, problems, mixed)));
            }
            int oks = 0;
            int errors = 0;
            int mgets = 0;
            int uncertainMgets = 0;
            for (Future<int[]> f : clients) {
                int[] counts = f.get();
                oks += counts[0];
                errors += counts[1];
                mgets += counts[2];
                uncertainMgets += counts[3];
            }
            assertEquals(List.of(), problems.subList(0, Math.min(problems.size(), 5)),
                    context + ": " + problems.size() + " problems, failure at " + failAt);
            assertEquals(failAt, stage.failedFrom(), context + ": the stage failed at the chosen seq");
            assertTrue(oks > 0 && errors > 0, context + ": MSETs answered OK " + oks + ", with an error " + errors);
            assertEquals(READERS * OPERATIONS, mgets, context);
            assertEquals(List.of(), t.fatals);
            System.out.println("MsetConcurrentReadersSocketTest: " + context + ", failed from " + failAt + "; MSET OK "
                    + oks + ", error " + errors + "; MGET " + mgets + " (" + uncertainMgets + " errors)");
        } finally {
            pool.shutdownNow();
        }
    }

    /** Counts: OK, error, 0, 0. */
    private static int[] runWriter(int writer, RespClient c, Random random, List<List<String>> groups, String context)
            throws Exception {
        int ok = 0;
        int error = 0;
        for (int done = 0; done < OPERATIONS; done += WINDOW) {
            List<String[]> window = new ArrayList<>();
            for (int i = 0; i < WINDOW; i++) {
                List<String> group = groups.get(random.nextInt(groups.size()));
                String id = "w" + writer + "." + (done + i);
                String[] command = new String[1 + 2 * group.size()];
                command[0] = "MSET";
                for (int k = 0; k < group.size(); k++) {
                    command[1 + 2 * k] = group.get(k);
                    command[2 + 2 * k] = id;
                }
                window.add(command);
            }
            c.send(window.toArray(String[][]::new));
            for (String reply : c.readTexts(WINDOW)) {
                if (reply.equals("+OK\r\n")) {
                    ok++;
                } else if (reply.startsWith("-UNCERTAIN persistence failed at seq ")
                        || reply.startsWith("-READONLY persistence failed at seq ")) {
                    error++;
                } else {
                    throw new AssertionError(context + ": MSET replied " + reply);
                }
            }
        }
        return new int[] {ok, error, 0, 0};
    }

    /** Counts: 0, 0, MGETs, MGETs answered with an error. */
    private static int[] runReader(RespClient c, Random random, List<List<String>> groups, List<String> problems,
            AtomicInteger mixed) throws Exception {
        int mgets = 0;
        int uncertain = 0;
        for (int done = 0; done < OPERATIONS; done += WINDOW) {
            List<String[]> window = new ArrayList<>();
            for (int i = 0; i < WINDOW; i++) {
                List<String> keys = new ArrayList<>(groups.get(random.nextInt(groups.size())));
                Collections.shuffle(keys, random);
                List<String> command = new ArrayList<>();
                command.add("MGET");
                command.addAll(keys);
                window.add(command.toArray(String[]::new));
            }
            c.send(window.toArray(String[][]::new));
            for (String[] command : window) {
                Result r = HistoryChecker.toResult(c.read());
                mgets++;
                if (r instanceof Result.Err e) {
                    if (!e.text().startsWith("UNCERTAIN persistence failed at seq ")) {
                        problems.add("MGET replied " + e);
                    }
                    uncertain++;
                    continue;
                }
                Set<String> ids = new HashSet<>();
                for (byte[] v : ((Result.Array) r).values()) {
                    ids.add(v == null ? "nil" : new String(v, StandardCharsets.UTF_8));
                }
                if (ids.size() != 1) {
                    mixed.incrementAndGet();
                    problems.add(String.join(" ", command) + " saw more than one MSET: " + ids);
                }
            }
        }
        return new int[] {0, 0, mgets, uncertain};
    }
}
