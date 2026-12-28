package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, sections 7 and 7a over sockets, on both connection layers: {@code MGET}'s replies, and
 * array replies streamed element by element, with no buffer sized by the whole reply.
 */
class MgetCommandsTest {

    private static String[] c(String... args) {
        return args;
    }

    @Test
    void mgetRepliesWithEachKeysValueOrNil() throws Exception {
        try (TestServer t = new TestServer()) {
            t.clock.freeze();
            RespClient c = t.client();
            c.send(c("SET", "a", "1"), c("SET", "empty", ""), c("SET", "e", "v", "PX", "100"),
                    c("MGET", "a", "missing", "a", "empty", "e"), c("mget", "missing"), c("MGET"), c("PING"));
            assertEquals(List.of("+OK\r\n", "+OK\r\n", "+OK\r\n",
                    "*5\r\n$1\r\n1\r\n$-1\r\n$1\r\n1\r\n$0\r\n\r\n$1\r\nv\r\n", "*1\r\n$-1\r\n",
                    "-ERR wrong number of arguments for 'mget' command\r\n", "+PONG\r\n"), c.readTexts(7));
            t.clock.advance(101);
            c.send(c("MGET", "e", "a", "e"));
            assertEquals("*3\r\n$-1\r\n$1\r\n1\r\n$-1\r\n", c.readText(), "an expired key is nil");
        }
    }

    /**
     * Small, empty, nil and large (above the 16 KiB written without a copy) elements mixed, in a
     * reply far longer than one 64 KiB buffer, so elements cross every buffer boundary. The bytes
     * must be exactly the reply's encoding.
     */
    @Test
    void mixedElementsCrossBufferBoundariesInOrder() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient c = t.client();
            int keys = 300;
            List<byte[]> values = new ArrayList<>();
            List<String[]> sets = new ArrayList<>();
            for (int i = 0; i < keys; i++) {
                int size = i % 50 == 0 ? 20_000 + i : i % 7 == 0 ? 0 : (i * 37) % 300;
                byte[] v = new byte[size];
                for (int j = 0; j < size; j++) {
                    v[j] = (byte) ('a' + (i + j) % 26);
                }
                values.add(i % 11 == 5 ? null : v);
                if (i % 11 != 5) {
                    sets.add(new String[] {"SET", "m" + i, new String(v, StandardCharsets.ISO_8859_1)});
                }
            }
            c.send(sets.toArray(String[][]::new));
            c.readTexts(sets.size());
            List<String> mget = new ArrayList<>(List.of("MGET"));
            java.io.ByteArrayOutputStream expected = new java.io.ByteArrayOutputStream();
            expected.writeBytes(("*" + (3 * keys) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < keys; i++) {
                    mget.add("m" + i);
                    byte[] v = values.get(i);
                    if (v == null) {
                        expected.writeBytes("$-1\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else {
                        expected.writeBytes(("$" + v.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                        expected.writeBytes(v);
                        expected.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                }
            }
            byte[] want = expected.toByteArray();
            assertTrue(want.length > 4 * 64 * 1024, "longer than several buffers: " + want.length);
            c.send(mget.toArray(String[]::new));
            byte[] got = c.socket.getInputStream().readNBytes(want.length);
            assertEquals(want.length, got.length, "the reply ended early");
            int at = Arrays.mismatch(want, got);
            assertEquals(-1, at, "first difference at byte " + at);
            c.send("PING");
            assertEquals("+PONG\r\n", c.readText());
        }
    }

    /** The bytes of {@code MGET} naming one value {@code count} times, produced a piece at a time. */
    private static final class ExpectedReply {
        final byte[] header;
        final byte[] element;
        final byte[] value;
        final long length;

        ExpectedReply(byte[] value, int count) {
            this.value = value;
            this.header = ("*" + count + "\r\n").getBytes(StandardCharsets.US_ASCII);
            this.element = ("$" + value.length + "\r\n").getBytes(StandardCharsets.US_ASCII);
            this.length = header.length + (long) count * (element.length + value.length + 2);
        }

        /** The expected byte at stream position {@code p}. */
        byte at(long p) {
            if (p < header.length) {
                return header[(int) p];
            }
            long within = (p - header.length) % (element.length + value.length + 2);
            if (within < element.length) {
                return element[(int) within];
            }
            within -= element.length;
            if (within < value.length) {
                return value[(int) within];
            }
            return within == value.length ? (byte) '\r' : (byte) '\n';
        }

        /** Index of the first byte of {@code buf[0..n)} that differs from the stream at {@code p}, or -1. */
        int mismatch(byte[] buf, int n, long p) {
            int i = 0;
            while (i < n) {
                long q = p + i;
                long within = q < header.length ? -1 : (q - header.length) % (element.length + value.length + 2);
                if (within >= element.length && within < element.length + value.length) {
                    // inside a value: compare a run at once
                    int from = (int) (within - element.length);
                    int run = Math.min(n - i, value.length - from);
                    int d = Arrays.mismatch(buf, i, i + run, value, from, from + run);
                    if (d >= 0) {
                        return i + d;
                    }
                    i += run;
                } else {
                    if (buf[i] != at(q)) {
                        return i;
                    }
                    i++;
                }
            }
            return -1;
        }
    }

    /**
     * ADR-009, section 7a (planted E23 and E23L): {@code MGET} naming one 64 MiB value 40 times is
     * a reply of about 2.5 GiB, above both the 2 GiB an array can hold and the test JVM's heap. A
     * client reads it as it arrives and keeps nothing but a count, and checks every byte against the
     * expected stream, to the trailing CRLF. Meanwhile: the connection's counted output is the whole
     * reply as a {@code long}; another client keeps getting answers; the server stays healthy; and
     * the live heap while the reply is written stays within {@link #STREAMING_HEAP_GROWTH} of the
     * live heap before it, so no copy of even one 64 MiB element is ever held.
     */
    @Test
    void aReplyAboveTwoGiBIsStreamed() throws Exception {
        int size = 64 << 20;
        int count = 40;
        byte[] value = new byte[size];
        for (int i = 0; i < size; i++) {
            value[i] = (byte) (i * 31 + 7);
        }
        ExpectedReply expected = new ExpectedReply(value, count);
        assertTrue(expected.length > Integer.MAX_VALUE, "the reply is above 2 GiB: " + expected.length);
        assertTrue(Runtime.getRuntime().maxMemory() < expected.length,
                "the heap (" + Runtime.getRuntime().maxMemory() + ") is smaller than the reply, so it cannot be held whole");
        try (TestServer t = new TestServer()) {
            RespClient big = t.client();
            big.sendRaw(RespClient.command("SET".getBytes(), "k".getBytes(), value));
            assertEquals("+OK\r\n", big.readText());
            value = null; // the server holds its own copy; the expected stream keeps a reference only
            Connection bigConnection = t.onlyConnection();
            RespClient other = t.client();
            String[] mget = new String[count + 1];
            mget[0] = "MGET";
            Arrays.fill(mget, 1, mget.length, "k");
            long liveBefore = TestServer.liveHeapWithoutClosedServers();
            big.send(mget);
            long overhead = t.server.config.replyOverhead();
            TestServer.await("the whole reply counted as output, as a long",
                    () -> bigConnection.credits.snapshot().output() == expected.length + overhead);

            AtomicBoolean reading = new AtomicBoolean(true);
            AtomicLong got = new AtomicLong();
            List<Long> pongsAt = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Throwable> otherErrors = new java.util.concurrent.CopyOnWriteArrayList<>();
            Thread pinger = Thread.ofPlatform().daemon().start(() -> {
                try {
                    while (reading.get()) {
                        other.send("PING");
                        assertEquals("+PONG\r\n", other.readText());
                        pongsAt.add(got.get());
                    }
                } catch (Throwable e) {
                    otherErrors.add(e);
                }
            });
            InputStream in = big.socket.getInputStream();
            byte[] buf = new byte[1 << 20];
            long position = 0;
            long nextCheckpoint = HEAP_CHECKPOINT;
            List<Long> liveDuring = new ArrayList<>();
            try {
                while (position < expected.length) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, expected.length - position));
                    assertTrue(n > 0, "the connection ended after " + position + " of " + expected.length + " bytes");
                    int d = expected.mismatch(buf, n, position);
                    assertEquals(-1, d, "byte " + (position + d) + " differs from the reply's encoding");
                    position += n;
                    got.set(position);
                    if (position >= nextCheckpoint && position < expected.length) {
                        liveDuring.add(liveHeap());
                        nextCheckpoint += HEAP_CHECKPOINT;
                    }
                }
            } finally {
                reading.set(false);
            }
            pinger.join(TestServer.LIMIT.toMillis());
            assertEquals(List.of(), otherErrors, "the other client");
            assertEquals(expected.length, position);
            long quarter = expected.length / 4;
            assertTrue(pongsAt.stream().anyMatch(p -> p > quarter && p < 3 * quarter),
                    "the other client was answered while the middle half of the reply was written: " + pongsAt.size()
                            + " answers");
            TestServer.await("the reply's output credit came back once its last byte was written",
                    () -> bigConnection.credits.snapshot().output() == 0);
            big.send("PING");
            assertEquals("+PONG\r\n", big.readText(), "the connection goes on after the reply");
            assertEquals(List.of(), t.fatals);
            long growth = liveDuring.stream().mapToLong(x -> x - liveBefore).max().orElseThrow();
            System.out.println("aReplyAboveTwoGiBIsStreamed: " + expected.length + " bytes; " + pongsAt.size()
                    + " PINGs answered meanwhile; live heap before " + liveBefore + ", during " + liveDuring
                    + "; most growth " + growth + " of " + STREAMING_HEAP_GROWTH + " allowed");
            assertTrue(liveDuring.size() >= expected.length / HEAP_CHECKPOINT - 1, "checkpoints taken: " + liveDuring.size());
            assertTrue(growth <= STREAMING_HEAP_GROWTH, "the live heap grew by " + growth
                    + " bytes while the reply was written (at most " + STREAMING_HEAP_GROWTH + "): " + liveDuring
                    + " against " + liveBefore + " before");
        }
    }

    /** Bytes read by the client between two live-heap readings: 9 or 10 readings in the 2.5 GiB reply. */
    private static final long HEAP_CHECKPOINT = 256L << 20;

    /**
     * How much the live heap may grow while the 2.5 GiB reply is written: 16 MiB, a quarter of one
     * element. Measured growth was 2.2 to 3.0 MiB in four runs on both layers (results log, step 4.3):
     * buffers, the 40-reference array, the other client's work and test bookkeeping. Holding a copy of
     * one element would add 64 MiB, and the reply whole 2.5 GiB, so either is caught with room to
     * spare, and the bound is over 5 times the most measured. The readings follow a full collection,
     * so garbage does not count.
     */
    private static final long STREAMING_HEAP_GROWTH = 16L << 20;

    /**
     * The heap in use after a full collection: what is reachable, not garbage. The server and the
     * client share this JVM, so it covers both; the client keeps only a 1 MiB read buffer.
     */
    private static long liveHeap() {
        Runtime r = Runtime.getRuntime();
        System.gc();
        return r.totalMemory() - r.freeMemory();
    }

    /**
     * ADR-009, section 7a with ADR-002, section 4: an {@code MGET} whose client stops reading is
     * counted at its full length, stops the connection's reading at once (the output limit), and is
     * closed by the stall rule; other clients are answered meanwhile. The stall rule runs on real
     * time, so this test waits its 2 s stall time, as BackpressureTest does.
     */
    @Test
    void anMgetWhoseClientStopsReadingIsStoppedThenClosedByTheStallRule() throws Exception {
        ServerConfig config = ServerConfig.defaults().withStallTime(Duration.ofSeconds(2));
        try (TestServer t = new TestServer(config, ControllableCommitStage.running())) {
            RespClient other = t.client();
            other.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[1 << 20]));
            assertEquals("+OK\r\n", other.readText());
            RespClient greedy = t.client(0, 0);
            TestServer.await("both connections registered", () -> t.server.connections().size() == 2);
            Connection greedyConnection = t.server.connections().stream()
                    .max(java.util.Comparator.comparingLong(x -> x.id)).orElseThrow();
            String[] mget = new String[41];
            mget[0] = "MGET";
            Arrays.fill(mget, 1, mget.length, "big");
            greedy.send(mget);
            long length = 4 + 40L * (("$" + (1 << 20) + "\r\n").length() + (1 << 20) + 2);
            assertTrue(length > config.outputSoftLimit());
            TestServer.await("the MGET executed", () -> greedyConnection.executed.get() == 1);
            assertTrue(greedyConnection.credits.snapshot().output() >= length,
                    "counted at its full length: " + greedyConnection.credits.snapshot());
            java.io.ByteArrayOutputStream pings = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 1_000; i++) {
                pings.writeBytes(RespClient.command("PING"));
            }
            greedy.sendRaw(pings.toByteArray()); // 14 KB: fits in the socket buffers, so sending does not block

            String stalled = "connection " + greedyConnection.id + ": stall rule:";
            long end = System.nanoTime() + config.stallTime().plus(TestServer.LIMIT).toNanos();
            while (!t.log.contains(stalled)) {
                assertTrue(System.nanoTime() < end, "the stall rule did not close the client; log " + t.log.lines());
                other.send("PING");
                assertEquals("+PONG\r\n", other.readText(), "other clients are answered");
            }
            assertEquals(1, greedyConnection.executed.get(),
                    "the output limit stopped the connection's reading: none of the PINGs sent after the MGET ran");
            long got = 0;
            InputStream in = greedy.socket.getInputStream();
            byte[] buf = new byte[1 << 20];
            try {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    got += n;
                }
            } catch (IOException reset) {
                // a reset ends the connection too
            }
            assertTrue(got < length, "the connection ended before the whole reply: " + got + " of " + length);
            other.send("PING");
            assertEquals("+PONG\r\n", other.readText());
        }
    }
}
