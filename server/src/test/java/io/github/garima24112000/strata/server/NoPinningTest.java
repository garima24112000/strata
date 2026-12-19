package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR-002, section 5: no virtual thread is pinned while 500 connections run commands. JFR's
 * {@code jdk.VirtualThreadPinned} is recorded in-process with no threshold. A deliberate pin first
 * shows that the recording would see one.
 */
@Tag("layer-independent") // the virtual-thread server only (it records pinned virtual threads): runs once, in :server:test
class NoPinningTest {
    private static final int CONNECTIONS = 500;
    private static final Object MONITOR = new Object();

    private static List<RecordedEvent> pinnedEvents(Runnable load) throws Exception {
        Path file = Files.createTempFile("strata-pinning", ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.VirtualThreadPinned").withoutThreshold().withStackTrace();
            recording.start();
            load.run();
            recording.stop();
            recording.dump(file);
            return RecordingFile.readAllEvents(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void theRecordingSeesADeliberatePin() throws Exception {
        List<RecordedEvent> events = pinnedEvents(() -> {
            try {
                Thread.ofVirtual().start(() -> {
                    synchronized (MONITOR) { // test code: a pin on purpose
                        LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
                    }
                }).join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(!events.isEmpty(), "the control pin was recorded");
    }

    @Test
    void fiveHundredConnectionsPinNothing() throws Exception {
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        List<RecordedEvent> events;
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running(), ReplyObserver.NONE,
                ServerConfig.Layer.THREADS)) {
            List<RespClient> clients = new ArrayList<>();
            for (int i = 0; i < CONNECTIONS; i++) {
                clients.add(t.client());
            }
            events = pinnedEvents(() -> {
                List<Future<?>> work = new ArrayList<>();
                for (int i = 0; i < CONNECTIONS; i++) {
                    RespClient c = clients.get(i);
                    int n = i;
                    work.add(pool.submit(() -> {
                        for (int r = 0; r < 20; r++) {
                            c.send(new String[] {"SET", "k" + n, "v" + r}, new String[] {"GET", "k" + n},
                                    new String[] {"DEL", "k" + n}, new String[] {"PING"});
                            assertEquals(4, c.readTexts(4).size());
                        }
                        return null;
                    }));
                }
                try {
                    for (Future<?> f : work) {
                        f.get(60, TimeUnit.SECONDS);
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), events.stream().map(e -> e.getThread() + " " + e.getStackTrace()).toList(),
                "pinned virtual threads");
    }
}
