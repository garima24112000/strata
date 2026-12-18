package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * A writer must never sleep with released replies waiting (journal, step 2.3): many round trips
 * whose replies are released when the commit thread reports, while each writer is busy writing.
 */
class WriterWakeupTest {
    private static final int CLIENTS = 16;
    private static final int ROUND_TRIPS = 1_500;

    @Test
    void manyRoundTripsWithRepliesReleasedFromTheCommitThread() throws Exception {
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running())) {
            List<Future<Integer>> clients = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                RespClient c = t.client();
                int client = i;
                clients.add(pool.submit(() -> {
                    for (int n = 0; n < ROUND_TRIPS; n++) {
                        // A write and a read of it: the reply waits for the commit thread's report.
                        c.send(new String[] {"SET", "k" + client, "v" + n}, new String[] {"GET", "k" + client}, new String[] {"PING"});
                        assertEquals(List.of("+OK\r\n", "$" + ("v" + n).length() + "\r\nv" + n + "\r\n", "+PONG\r\n"), c.readTexts(3),
                                "client " + client + " round trip " + n);
                    }
                    return ROUND_TRIPS;
                }));
            }
            for (Future<Integer> f : clients) {
                assertEquals(ROUND_TRIPS, f.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
