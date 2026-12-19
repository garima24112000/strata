package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ImmediateCommitStage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * The fairness measurement of step 3.2 (ADR-001, section 2: per-turn budget). Test code only, never
 * in the production jar; {@code scripts/bench-fairness.sh} runs each part in its own JVM:
 *
 * <ul>
 *   <li>{@code server PORT BUDGET [threads|event-loop]}: the production server's settings and commit
 *       stage, with the event loop's budgets: BUDGET is the commands per turn, or COMMANDS:REPLIES
 *       for both; {@code none} for no budget; a budget not given keeps its default. Prints "ready".
 *   <li>{@code flood PORT START_MILLIS SECONDS [PAUSE_MILLIS]}: one connection; one thread writes
 *       inline {@code PING}s back to back, 10,000 per write, another reads the replies. Prints the
 *       replies read between START_MILLIS (epoch) and SECONDS later, per second. With PAUSE_MILLIS,
 *       the reader stops for that long after every 1 MiB, so replies pile up on the server and are
 *       then written as fast as the client takes them.
 *   <li>{@code paced PORT START_MILLIS SECONDS INTERVAL_MICROS [SLOW_MILLIS]}: one connection; one inline
 *       {@code PING} at each multiple of the interval, waiting for its reply before the next (a PING
 *       whose time has passed is sent at once). Prints the count and the p50, p99 and largest time
 *       from sending a PING to reading its reply. A count below SECONDS / INTERVAL means the replies
 *       were too slow to keep the pace. (Measured from the due time instead, one slow phase would
 *       add its delay to every later PING, and the numbers would grow with the run's length.)
 *       With SLOW_MILLIS, every PING that took longer is also printed, after that line, as
 *       {@code slow SENT_EPOCH_MILLIS LATENCY_MILLIS} (the send time on the wall clock, to three
 *       decimals), so it can be lined up with the GC logs of the JVMs.
 * </ul>
 */
public final class LoopFairnessBench {
    private static final byte[] PING = "PING\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int PONG_LENGTH = "+PONG\r\n".length();

    private LoopFairnessBench() {
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "server" -> server(Integer.parseInt(args[1]), args[2], args.length > 3 ? args[3] : "event-loop");
            case "flood" -> flood(Integer.parseInt(args[1]), Long.parseLong(args[2]), Integer.parseInt(args[3]),
                    args.length > 4 ? Integer.parseInt(args[4]) : 0);
            case "paced" -> paced(Integer.parseInt(args[1]), Long.parseLong(args[2]), Integer.parseInt(args[3]),
                    Integer.parseInt(args[4]), args.length > 5 ? Integer.parseInt(args[5]) : 0);
            default -> throw new IllegalArgumentException("server, flood or paced: " + args[0]);
        }
    }

    private static void server(int port, String budget, String layer) throws Exception {
        String[] budgets = budget.split(":");
        ServerConfig config = ServerConfig.defaults().withPort(port)
                .withConnectionLayer("threads".equals(layer) ? ServerConfig.Layer.THREADS : ServerConfig.Layer.EVENT_LOOP)
                .withLoopCommandsPerTurn(budgetOf(budgets[0]));
        if (budgets.length > 1) {
            config = config.withLoopRepliesPerTurn(budgetOf(budgets[1]));
        }
        StrataServer server = StrataServer.start(config, new ImmediateCommitStage(), ServerLog.stderr(),
                cause -> System.exit(1));
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(server::close));
        System.out.println("ready " + server.address());
        System.out.flush();
        server.terminated().join();
    }

    private static int budgetOf(String s) {
        return "none".equals(s) ? Integer.MAX_VALUE : Integer.parseInt(s);
    }

    private static Socket connect(int port) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress("127.0.0.1", port), 10_000);
        return s;
    }

    private static void sleepUntil(long epochMillis) {
        long ms;
        while ((ms = epochMillis - System.currentTimeMillis()) > 0) {
            LockSupport.parkNanos(ms * 1_000_000L);
        }
    }

    private static void flood(int port, long startMillis, int seconds, int pauseMillis) throws Exception {
        Socket s = connect(port);
        byte[] chunk = new byte[PING.length * 10_000];
        for (int i = 0; i < 10_000; i++) {
            System.arraycopy(PING, 0, chunk, i * PING.length, PING.length);
        }
        long endMillis = startMillis + seconds * 1000L;
        Thread writer = Thread.ofPlatform().daemon().start(() -> {
            try {
                OutputStream out = s.getOutputStream();
                while (System.currentTimeMillis() < endMillis) {
                    out.write(chunk);
                }
            } catch (IOException e) {
                // the reader reports
            }
        });
        InputStream in = s.getInputStream();
        byte[] buf = new byte[1 << 16];
        long before = -1;
        long bytes = 0;
        long sincePause = 0;
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                throw new IOException("the server closed the connection");
            }
            bytes += n;
            sincePause += n;
            if (pauseMillis > 0 && sincePause >= 1 << 20) {
                sincePause = 0;
                Thread.sleep(pauseMillis);
            }
            long now = System.currentTimeMillis();
            if (before < 0 && now >= startMillis) {
                before = bytes;
            }
            if (now >= endMillis) {
                break;
            }
        }
        long replies = (bytes - before) / PONG_LENGTH;
        System.out.printf(Locale.ROOT, "flood replies_per_s %.0f%n", replies / (double) seconds);
        s.close();
        writer.join(1000);
    }

    private static void paced(int port, long startMillis, int seconds, int intervalMicros, int slowMillis)
            throws Exception {
        Socket s = connect(port);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();
        byte[] reply = new byte[PONG_LENGTH];
        int max = (int) (seconds * 1_000_000L / intervalMicros);
        long[] latency = new long[max];
        long[] sentAt = new long[max];
        sleepUntil(startMillis);
        long start = System.nanoTime();
        // The wall clock at the start, to turn send times into epoch times for the slow PINGs.
        long wallAtStartNanos = System.currentTimeMillis() * 1_000_000L;
        long nanoAtStart = System.nanoTime();
        long end = start + seconds * 1_000_000_000L;
        int n = 0;
        for (int i = 0; i < max; i++) {
            long due = start + i * intervalMicros * 1000L;
            long wait;
            while ((wait = due - System.nanoTime()) > 0) {
                LockSupport.parkNanos(wait);
            }
            if (System.nanoTime() >= end) {
                break;
            }
            long sent = System.nanoTime();
            out.write(PING);
            int got = 0;
            while (got < reply.length) {
                int r = in.read(reply, got, reply.length - got);
                if (r < 0) {
                    throw new IOException("the server closed the connection");
                }
                got += r;
            }
            sentAt[n] = sent;
            latency[n++] = System.nanoTime() - sent;
        }
        long[] sorted = Arrays.copyOf(latency, n);
        Arrays.sort(sorted);
        System.out.printf(Locale.ROOT, "paced count %d p50_us %.0f p99_us %.0f max_us %.0f%n", n,
                sorted[n / 2] / 1e3, sorted[Math.min(n - 1, (int) (n * 0.99))] / 1e3, sorted[n - 1] / 1e3);
        if (slowMillis > 0) {
            for (int i = 0; i < n; i++) {
                if (latency[i] > slowMillis * 1_000_000L) {
                    System.out.printf(Locale.ROOT, "slow %.3f %.3f%n",
                            (wallAtStartNanos + (sentAt[i] - nanoAtStart)) / 1e6, latency[i] / 1e6);
                }
            }
        }
        s.close();
    }
}
