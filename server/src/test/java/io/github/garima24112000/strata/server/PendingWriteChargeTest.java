package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * A pending write holds no more heap than the pending-write credit it is charged (ADR-002, section 4;
 * ADR-010, section 2): otherwise the heap can run out before the credit does (journal, 2026-12-22). With
 * the commit stage paused, connections pipeline small writes up to their limit of unanswered commands;
 * the growth of the live heap (after a collection) is compared with the credit in use. The growth
 * includes the connections, whose share per write is what a full pipeline makes it.
 */
class PendingWriteChargeTest {
    private static final int CONNECTIONS = 32;
    /** The server's limit of unanswered commands per connection. */
    private static final int PIPELINE = 1_024;

    @Test
    void aSmallSetHoldsAtMostItsCharge() throws Exception {
        check("SET, distinct keys", CONNECTIONS, PIPELINE, i -> new String[] {"SET", key(i), "v"});
    }

    @Test
    void aSmallPushToADistinctKeyHoldsAtMostItsCharge() throws Exception {
        check("RPUSH, distinct keys", CONNECTIONS, PIPELINE, i -> new String[] {"RPUSH", key(i), "v"});
        check("LPUSH, distinct keys", CONNECTIONS, PIPELINE, i -> new String[] {"LPUSH", key(i), "v"});
    }

    @Test
    void anMsetHoldsAtMostItsCharge() throws Exception {
        int pairs = 5_000;
        check("MSET of " + pairs + " pairs", 4, 5, i -> {
            String[] args = new String[1 + 2 * pairs];
            args[0] = "MSET";
            for (int p = 0; p < pairs; p++) {
                args[1 + 2 * p] = key(i * pairs + p);
                args[2 + 2 * p] = "v";
            }
            return args;
        });
    }

    @Test
    void aPushOfManyElementsHoldsAtMostItsCharge() throws Exception {
        check("LPUSH of 50,000 elements", 4, 5, i -> {
            String[] args = new String[2 + 50_000];
            Arrays.fill(args, "v");
            args[0] = "LPUSH";
            args[1] = key(i);
            return args;
        });
    }

    @Test
    void aSmallHsetHoldsAtMostItsCharge() throws Exception {
        check("HSET, distinct keys", CONNECTIONS, PIPELINE, i -> new String[] {"HSET", key(i), "f", "v"});
        check("HSET, one key, distinct fields", CONNECTIONS, PIPELINE, i -> new String[] {"HSET", "h", key(i), "v"});
    }

    @Test
    void anHsetOfManyFieldsHoldsAtMostItsCharge() throws Exception {
        int fields = 5_000;
        check("HSET of " + fields + " fields", 4, 5, i -> {
            String[] args = new String[2 + 2 * fields];
            args[0] = "HSET";
            args[1] = key(i);
            for (int f = 0; f < fields; f++) {
                args[2 + 2 * f] = key(f);
                args[3 + 2 * f] = "v";
            }
            return args;
        });
    }

    /** Every second command removes all but one field of the hash the command before it created. */
    @Test
    void anHdelOfManyFieldsHoldsAtMostItsCharge() throws Exception {
        int fields = 5_000;
        check("HSET of " + fields + " fields, then HDEL of all but one", 4, 6, i -> {
            boolean set = i % 2 == 0;
            String[] args = new String[set ? 2 + 2 * fields : 1 + fields];
            args[0] = set ? "HSET" : "HDEL";
            args[1] = key(i / 2);
            for (int f = 0; f < (set ? fields : fields - 1); f++) {
                args[2 + (set ? 2 * f : f)] = key(f);
                if (set) {
                    args[3 + 2 * f] = "v";
                }
            }
            return args;
        });
    }

    private static String key(int i) {
        return String.format(Locale.ROOT, "%08d", i);
    }

    private static void check(String what, int connections, int commands, IntFunction<String[]> command) throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused())) {
            List<RespClient> clients = new ArrayList<>();
            long before = TestServer.liveHeapWithoutClosedServers();
            int n = 0;
            for (int c = 0; c < connections; c++) {
                RespClient client = t.client();
                clients.add(client);
                ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
                for (int i = 0; i < commands; i++) {
                    pipeline.writeBytes(RespClient.command(command.apply(n++)));
                }
                client.sendRaw(pipeline.toByteArray());
            }
            long writes = n;
            TestServer.await(writes + " writes pending", () -> t.view(v -> v.lastAssigned()) == writes);
            long held = liveHeap() - before;
            long charged = t.server.creditSnapshot().pendingWriteInUse();
            System.out.printf(Locale.ROOT, "PendingWriteChargeTest (%s): %s: %d writes hold %d bytes each, charged %d; headroom %.0f%%%n",
                    t.server.layer() instanceof EventLoop ? "event-loop" : "threads", what, writes, held / writes, charged / writes,
                    100.0 * (charged - held) / held);
            assertTrue(held > writes * 100, "the measurement saw the writes: " + held + " bytes for " + writes);
            assertTrue(held <= charged, what + ": " + writes + " pending writes hold " + held + " bytes of heap, but are charged "
                    + charged);
            t.stage.releaseAll();
            TestServer.await("the credit came back", () -> t.server.creditSnapshot().pendingWriteInUse() == 0);
            assertEquals(List.of(), t.fatals);
        }
    }

    private static long liveHeap() {
        Runtime r = Runtime.getRuntime();
        System.gc();
        return r.totalMemory() - r.freeMemory();
    }
}
