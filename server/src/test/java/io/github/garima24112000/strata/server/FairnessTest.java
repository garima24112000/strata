package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * One client pipelines 1,000,000 PINGs and another slowly reads a 64 MiB GET; a third client's PINGs
 * are answered all the while (ADR-001, section 2: per-turn budget; on the threads server each
 * connection has its own threads). Both servers.
 *
 * <p>Nothing is timed: the third client makes {@link #ROUND_TRIPS} round trips, and each must be
 * answered while the pipelining client still has replies to come and the slow reader still has
 * bytes to read. A server that served one connection until it had nothing left would answer the
 * third client only after one of them had finished.
 */
class FairnessTest {
    private static final int PINGS = 1_000_000;
    private static final int VALUE = 64 << 20;
    private static final int ROUND_TRIPS = 50;
    private static final byte[] PING = "PING\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int PONG = "+PONG\r\n".length();

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void aThirdClientIsAnsweredWhileOneFloodsAndOneReadsALargeReplySlowly() throws Exception {
        try (TestServer t = new TestServer()) {
            RespClient setup = t.client();
            setup.sendRaw(RespClient.command("SET".getBytes(), "big".getBytes(), new byte[VALUE]));
            assertEquals("+OK\r\n", setup.readText());

            // The slow reader: 64 KiB, then a pause, until told to read the rest at full speed.
            RespClient slow = t.client(64 * 1024);
            long slowTotal = ("$" + VALUE + "\r\n").length() + (long) VALUE + 2;
            AtomicLong slowRead = new AtomicLong();
            AtomicBoolean hurry = new AtomicBoolean();
            slow.send("GET", "big");
            CompletableFuture<Void> slowDone = CompletableFuture.runAsync(() -> readAll(slow, slowTotal, slowRead, hurry),
                    Thread::startVirtualThread);

            // The flood: 1,000,000 inline PINGs written back to back, the replies read by another thread.
            RespClient flood = t.client();
            AtomicLong floodRead = new AtomicLong();
            CompletableFuture<Void> floodSent = CompletableFuture.runAsync(() -> sendPings(flood), Thread::startVirtualThread);
            CompletableFuture<Void> floodDone = CompletableFuture.runAsync(
                    () -> readAll(flood, (long) PINGS * PONG, floodRead, new AtomicBoolean(true)), Thread::startVirtualThread);

            TestServer.await("the flood and the slow reader under way",
                    () -> floodRead.get() >= 1_000L * PONG && slowRead.get() >= 64 * 1024);
            RespClient third = t.client();
            for (int i = 0; i < ROUND_TRIPS; i++) {
                third.send("PING");
                assertEquals("+PONG\r\n", third.readText(), "round trip " + i);
                assertTrue(floodRead.get() < (long) PINGS * PONG, "round trip " + i + " was answered only after the "
                        + "flood's last reply");
                assertTrue(slowRead.get() < slowTotal, "round trip " + i + " was answered only after the large reply");
            }

            hurry.set(true);
            floodSent.get(TestServer.LIMIT.toSeconds() * 6, TimeUnit.SECONDS);
            floodDone.get(TestServer.LIMIT.toSeconds() * 6, TimeUnit.SECONDS);
            slowDone.get(TestServer.LIMIT.toSeconds() * 6, TimeUnit.SECONDS);
            assertEquals((long) PINGS * PONG, floodRead.get(), "every PING answered");
            assertEquals(slowTotal, slowRead.get(), "the whole value read");
        }
    }

    private static void sendPings(RespClient c) {
        byte[] chunk = new byte[PING.length * 10_000];
        for (int i = 0; i < 10_000; i++) {
            System.arraycopy(PING, 0, chunk, i * PING.length, PING.length);
        }
        try {
            OutputStream out = c.socket.getOutputStream();
            for (int sent = 0; sent < PINGS; sent += 10_000) {
                out.write(chunk);
            }
            out.flush();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Reads {@code total} bytes, counting them; pauses 5 ms after every 64 KiB until {@code hurry}. */
    private static void readAll(RespClient c, long total, AtomicLong read, AtomicBoolean hurry) {
        try {
            InputStream in = c.socket.getInputStream();
            byte[] buf = new byte[64 * 1024];
            while (read.get() < total) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, total - read.get()));
                if (n < 0) {
                    throw new IOException("the connection ended after " + read.get() + " of " + total + " bytes");
                }
                read.addAndGet(n);
                if (!hurry.get()) {
                    Thread.sleep(5);
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
