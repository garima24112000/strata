package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR-002, section 8, with a fake accept source and a fake clock, so the back-off is checked
 * exactly and without real waiting.
 */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class AcceptorTest {

    /** Time advances only by the acceptor's pauses. */
    private static final class FakeClock implements Acceptor.Clock {
        long now;
        final List<Long> pauses = new ArrayList<>();

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void pause(long nanos) {
            pauses.add(nanos / 1_000_000);
            now += nanos;
        }
    }

    /** Fails with "Too many open files" a number of times, then accepts once; then the listener closes. */
    private static final class FailingSource implements Acceptor.Source {
        final List<Object> script;
        int calls;

        FailingSource(List<Object> script) {
            this.script = script;
        }

        @Override
        public SocketChannel accept() throws IOException {
            if (calls >= script.size()) {
                throw new ClosedChannelException();
            }
            Object next = script.get(calls++);
            if (next instanceof SocketChannel c) {
                return c;
            }
            throw new IOException("Too many open files");
        }
    }

    @Test
    void failuresBackOffDoublingToOneSecondLogAtMostOncePerSecondAndResetAfterASuccess() throws Exception {
        List<Object> script = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            script.add("fail");
        }
        SocketChannel channel = SocketChannel.open();
        script.add(channel);
        script.add("fail");
        FailingSource source = new FailingSource(script);
        FakeClock clock = new FakeClock();
        RecordingLog log = new RecordingLog();
        List<SocketChannel> accepted = new ArrayList<>();
        List<Throwable> bugs = new ArrayList<>();

        new Acceptor(source, accepted::add, log, clock, bugs::add).run(); // returns when the source "closes"

        assertEquals(List.of(channel), accepted, "it kept running and accepted the next connection");
        assertEquals(List.of(10L, 20L, 40L, 80L, 160L, 320L, 640L, 1000L, 1000L, 1000L, 1000L, 1000L, 10L), clock.pauses,
                "10 ms doubling to 1 s; back to 10 ms after a success");
        long logs = log.lines().stream().filter(l -> l.contains("accept failed")).count();
        long seconds = clock.now / 1_000_000_000L;
        assertTrue(logs <= seconds + 1, logs + " logs in " + seconds + " s of fake time");
        assertTrue(log.contains("accept failed 1 time(s) since the last report: Too many open files"));
        assertTrue(log.lines().stream().anyMatch(l -> l.matches(".*accept failed [2-9] time\\(s\\).*")),
                "later logs count the failures in between: " + log.lines());
        assertEquals(List.of(), bugs);
        channel.close();
    }

    @Test
    void anUnexpectedExceptionIsABugNotABackOff() {
        RuntimeException boom = new IllegalStateException("bug");
        List<Throwable> bugs = new ArrayList<>();
        new Acceptor(() -> {
            throw boom;
        }, c -> { }, new RecordingLog(), new FakeClock(), bugs::add).run();
        assertEquals(1, bugs.size());
        assertSame(boom, bugs.get(0));
    }
}
