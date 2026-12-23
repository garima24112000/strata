package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.CommitListener;
import io.github.garima24112000.strata.engine.CommitRecord;
import io.github.garima24112000.strata.engine.CommitStage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * How much heap the pending writes take when the commit stage does not commit and clients send small
 * writes until the pending-write credit is full (scripts/bench-pending-heap.sh; ADR-010, section 2,
 * "Known limit"). Test code; not a test.
 *
 * <p>{@code server <port> <threads|event-loop>}: the production server with its default limits and a
 * commit stage that never reports (it keeps nothing, so every byte measured is the server's own).
 * Prints one line a second, and a {@code FULL} line with the live heap after a collection once the
 * writes in flight stop growing (for {@code gets-held} the writes are few: one per connection, then reads
 * that wait for it; the reads take no write credit). {@code flood <port> <kind> <connections> <commands per connection>
 * <first number>}: opens the connections, pipelines the commands on each without reading, says
 * {@code sent}, and keeps the connections open until it is stopped.
 */
public final class PendingWriteHeapBench {
    private static final long MIB = 1 << 20;

    private PendingWriteHeapBench() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("server")) {
            server(Integer.parseInt(args[1]), Main.layer(args[2]));
        } else if (args.length == 6 && args[0].equals("flood")) {
            flood(Integer.parseInt(args[1]), args[2], Integer.parseInt(args[3]), Integer.parseInt(args[4]),
                    Long.parseLong(args[5]));
        } else {
            System.err.println("usage: PendingWriteHeapBench server PORT LAYER | flood PORT KIND CONNECTIONS COMMANDS FIRST");
            System.exit(2);
        }
    }

    /** Takes every record and never reports: a disk that has stopped answering. */
    private static final class StoppedStage implements CommitStage {
        volatile long submitted;

        @Override
        public void start(CommitListener listener) {
            // nothing is ever reported
        }

        @Override
        public void submit(CommitRecord record) {
            submitted = record.seq();
        }

        @Override
        public void close() {
            // the process is stopped by its script
        }
    }

    private static void server(int port, ServerConfig.Layer layer) throws Exception {
        StoppedStage stage = new StoppedStage();
        ServerConfig config = ServerConfig.defaults().withPort(port).withConnectionLayer(layer);
        StrataServer server = StrataServer.start(config, stage, ServerLog.stderr(), cause -> {
            System.out.println("DIED writes " + stage.submitted + " cause " + cause);
            System.out.flush();
            Runtime.getRuntime().halt(1); // as Main: a fatal error ends the process
        });
        Runtime rt = Runtime.getRuntime();
        System.gc();
        long base = rt.totalMemory() - rt.freeMemory();
        System.out.printf(Locale.ROOT, "START heap_max_mib %d live_mib %d credit_bytes %d%n", rt.maxMemory() / MIB, base / MIB,
                config.pendingWriteBytes());
        long last = 0;
        int still = 0;
        boolean told = false;
        while (true) {
            Thread.sleep(1000);
            long writes = stage.submitted;
            Credits.Snapshot s = server.credits.snapshot();
            System.out.printf(Locale.ROOT, "writes %d credit_mib %d connections %d waiting %d heap_used_mib %d%n", writes,
                    s.pendingWriteInUse() / MIB, s.connections(), s.pendingWriteWaiters(), (rt.totalMemory() - rt.freeMemory()) / MIB);
            still = writes == last ? still + 1 : 0;
            last = writes;
            if (writes > 0 && still == 10 && !told) {
                told = true;
                System.gc();
                long live = rt.totalMemory() - rt.freeMemory();
                System.out.printf(Locale.ROOT,
                        "FULL writes %d credit_bytes %d connections %d waiting %d live_mib %d live_bytes_per_write %d credit_bytes_per_write %d%n",
                        writes, s.pendingWriteInUse(), s.connections(), s.pendingWriteWaiters(), live / MIB,
                        (live - base) / writes, s.pendingWriteInUse() / writes);
            }
        }
    }

    private static final int PAIRS = 50_000;

    private static byte[] request(String kind, long number) {
        byte[] key = String.format(Locale.ROOT, "%08x", number).getBytes(StandardCharsets.US_ASCII);
        byte[] one = {'k'};
        byte[] v = {'v'};
        return switch (kind) {
            case "set-one-key", "gets-held" -> RespClient.command(bytes("SET"), one, v);
            case "set-keys" -> RespClient.command(bytes("SET"), key, v);
            case "rpush-one-key" -> RespClient.command(bytes("RPUSH"), one, v);
            case "rpush-keys" -> RespClient.command(bytes("RPUSH"), key, v);
            case "mset-pairs" -> {
                byte[][] args = new byte[1 + 2 * PAIRS][];
                args[0] = bytes("MSET");
                for (int i = 0; i < PAIRS; i++) {
                    args[1 + 2 * i] = bytes(String.format(Locale.ROOT, "%08x", number * PAIRS + i));
                    args[2 + 2 * i] = v;
                }
                yield RespClient.command(args);
            }
            case "rpush-elements" -> {
                byte[][] args = new byte[2 + 2 * PAIRS][];
                java.util.Arrays.fill(args, v);
                args[0] = bytes("RPUSH");
                args[1] = one;
                yield RespClient.command(args);
            }
            default -> throw new IllegalArgumentException("unknown kind: " + kind);
        };
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static void flood(int port, String kind, int connections, int commands, long first) throws Exception {
        List<SocketChannel> open = new ArrayList<>();
        long number = first;
        String end = "sent";
        try {
            for (int c = 0; c < connections && end.equals("sent"); c++) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                for (int i = 0; i < commands; i++) {
                    // gets-held: one SET per connection, then reads that wait for it
                    boolean read = kind.equals("gets-held") && i > 0;
                    all.writeBytes(read ? RespClient.command("GET", "k") : request(kind, number));
                    number++;
                }
                SocketChannel channel = SocketChannel.open();
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                channel.connect(new InetSocketAddress("127.0.0.1", port));
                channel.configureBlocking(false);
                open.add(channel);
                ByteBuffer out = ByteBuffer.wrap(all.toByteArray());
                long lastProgress = System.nanoTime();
                while (out.hasRemaining()) {
                    if (channel.write(out) > 0) {
                        lastProgress = System.nanoTime();
                    } else if (System.nanoTime() - lastProgress > 15_000_000_000L) {
                        end = "stopped accepting";
                        break;
                    } else {
                        Thread.sleep(1);
                    }
                }
            }
        } catch (IOException e) {
            end = "failed: " + e.getMessage();
        }
        System.out.println(end + ": connections " + open.size() + ", commands " + (number - first));
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
