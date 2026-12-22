package io.github.garima24112000.strata.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The client of scripts/bench-multikey.sh (ADR-009, section 8): how long one command naming
 * 1,048,575 keys holds up a {@code PING} on another connection, against any RESP server (Strata on
 * either layer, or redis-server). Test code; not a test.
 *
 * <p>{@code run <port> <keys> <rounds>}: loads keys {@code k0000000}... with the value {@code v}
 * (pipelined, replies read on another thread). Then, in each round, for {@code EXISTS}, {@code MGET},
 * {@code MSET} and {@code DEL} in turn (the keys are loaded again before each {@code DEL}): a second
 * connection sends {@code PING} one at a time and waits for each reply, while the first sends the
 * command naming every key ({@code MSET}: the first keys / 2 keys, each with {@code v}, so the
 * request has as many arguments) and reads its whole reply (checked: its length, header and final CRLF). Prints
 * one line per command and round: the largest {@code PING} round trip that overlapped the command,
 * how many {@code PING}s overlapped it, and the time from the command's last byte sent to its reply's
 * last byte read.
 *
 * <p>{@code collections <port> <elements,...> <rounds>} (ADR-010, section 6): the same measurement for one
 * command on one large list or hash, for each size: {@code LRANGE 0 -1}, {@code LPOP} with a count of every
 * element, {@code HGETALL}, {@code DEL} of the list and {@code DEL} of the hash. Elements, fields and
 * values are 10 bytes. The list and the hash are loaded again before a command that needs them, and the
 * bench waits a moment after loading, so what it measures is the command.
 */
public final class MultiKeyBench {
    private MultiKeyBench() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].equals("collections")) {
            collections(Integer.parseInt(args[1]), Arrays.stream(args[2].split(",")).mapToInt(Integer::parseInt).toArray(),
                    Integer.parseInt(args[3]));
            return;
        }
        if (args.length != 4 || !args[0].equals("run")) {
            System.err.println("usage: MultiKeyBench run <port> <keys> <rounds> | collections <port> <elements,...> <rounds>");
            System.exit(2);
        }
        int port = Integer.parseInt(args[1]);
        int keys = Integer.parseInt(args[2]);
        int rounds = Integer.parseInt(args[3]);
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
        try (Socket main = connect(address); Socket pinger = connect(address)) {
            load(main, keys);
            for (int round = 1; round <= rounds; round++) {
                for (String command : new String[] {"EXISTS", "MGET", "MSET", "DEL"}) {
                    if (command.equals("DEL") && round > 1) {
                        load(main, keys);
                    }
                    Result r = measure(main, pinger, command, keys);
                    System.out.printf(Locale.ROOT, "%d\t%s\t%d\t%.1f\t%d\t%.1f%n", round, command, keys, r.worstPingMs, r.pings,
                            r.replyMs);
                }
                load(main, keys); // DEL removed them
            }
        }
    }

    private static void collections(int port, int[] sizes, int rounds) throws Exception {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
        try (Socket main = connect(address); Socket pinger = connect(address)) {
            for (int size : sizes) {
                for (int round = 1; round <= rounds; round++) {
                    loadCollection(main, true, size);
                    print(round, "LRANGE", size, measure(main, pinger, "LRANGE", RespClient.command("LRANGE", "l", "0", "-1"),
                            ascii("*" + size + "\r\n"), 17L * size));
                    print(round, "LPOP", size, measure(main, pinger, "LPOP", RespClient.command("LPOP", "l", Integer.toString(size)),
                            ascii("*" + size + "\r\n"), 17L * size));
                    loadCollection(main, true, size);
                    print(round, "DEL-list", size, measure(main, pinger, "DEL", RespClient.command("DEL", "l"), ascii(":1\r\n"), 0));
                    loadCollection(main, false, size);
                    print(round, "HGETALL", size, measure(main, pinger, "HGETALL", RespClient.command("HGETALL", "h"),
                            ascii("*" + 2L * size + "\r\n"), 34L * size));
                    print(round, "DEL-hash", size, measure(main, pinger, "DEL", RespClient.command("DEL", "h"), ascii(":1\r\n"), 0));
                }
            }
        }
    }

    private static void print(int round, String command, int size, Result r) {
        System.out.printf(Locale.ROOT, "%d\t%s\t%d\t%.1f\t%d\t%.1f%n", round, command, size, r.worstPingMs, r.pings, r.replyMs);
    }

    /** One list "l" or hash "h" of {@code size} elements or fields, 1,000 per command, each reply read before the next. */
    private static void loadCollection(Socket s, boolean list, int size) throws IOException {
        InputStream in = s.getInputStream();
        for (int from = 0; from < size; from += 1_000) {
            int n = Math.min(1_000, size - from);
            byte[][] args = new byte[2 + (list ? n : 2 * n)][];
            args[0] = ascii(list ? "RPUSH" : "HSET");
            args[1] = ascii(list ? "l" : "h");
            for (int i = 0; i < n; i++) {
                byte[] element = ascii(String.format(Locale.ROOT, "%010d", from + i));
                if (list) {
                    args[2 + i] = element;
                } else {
                    args[2 + 2 * i] = element;
                    args[3 + 2 * i] = element;
                }
            }
            s.getOutputStream().write(RespClient.command(args));
            byte[] want = ascii(":" + (list ? from + n : n) + "\r\n");
            byte[] got = in.readNBytes(want.length);
            if (!Arrays.equals(got, want)) {
                throw new IOException("loading: unexpected reply " + new String(got, StandardCharsets.ISO_8859_1));
            }
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** Reads exactly {@code length} bytes, which must end in CRLF. */
    private static void skip(InputStream in, long length) throws IOException {
        byte[] buf = new byte[1 << 16];
        int beforeLast = 0;
        int last = 0;
        for (long got = 0; got < length; ) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, length - got));
            if (n < 0) {
                throw new IOException("connection ended after " + got + " of " + length + " bytes");
            }
            beforeLast = n > 1 ? buf[n - 2] : last;
            last = buf[n - 1];
            got += n;
        }
        if (length > 0 && (beforeLast != '\r' || last != '\n')) {
            throw new IOException("the reply does not end where its length says");
        }
    }

    private record Result(double worstPingMs, int pings, double replyMs) {
    }

    private static Socket connect(InetSocketAddress address) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(address, 10_000);
        s.setSoTimeout(120_000);
        return s;
    }

    private static byte[] key(int i) {
        return String.format(Locale.ROOT, "k%07d", i).getBytes(StandardCharsets.US_ASCII);
    }

    /** SET every key to "v", pipelined in batches; replies read on another thread, so nothing waits on the other. */
    private static void load(Socket s, int keys) throws Exception {
        long expected = 5L * keys; // +OK\r\n
        AtomicBoolean failed = new AtomicBoolean();
        Thread reader = Thread.ofPlatform().start(() -> {
            try {
                drain(s.getInputStream(), expected, "+OK\r\n".getBytes(StandardCharsets.US_ASCII));
            } catch (IOException e) {
                failed.set(true);
                e.printStackTrace();
            }
        });
        OutputStream out = s.getOutputStream();
        ByteArrayOutputStream batch = new ByteArrayOutputStream(1 << 20);
        for (int i = 0; i < keys; i++) {
            batch.writeBytes(RespClient.command("SET".getBytes(StandardCharsets.US_ASCII), key(i), new byte[] {'v'}));
            if (batch.size() > (1 << 20) - 64 || i == keys - 1) {
                batch.writeTo(out);
                batch.reset();
            }
        }
        out.flush();
        reader.join();
        if (failed.get()) {
            throw new IOException("loading the keys failed");
        }
    }

    /** Reads exactly {@code length} bytes, checking that they are {@code unit} repeated. */
    private static void drain(InputStream in, long length, byte[] unit) throws IOException {
        byte[] buf = new byte[1 << 16];
        long got = 0;
        while (got < length) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, length - got));
            if (n < 0) {
                throw new IOException("connection ended after " + got + " of " + length + " bytes");
            }
            for (int i = 0; i < n; i++) {
                if (buf[i] != unit[(int) ((got + i) % unit.length)]) {
                    throw new IOException("unexpected reply byte at " + (got + i));
                }
            }
            got += n;
        }
    }

    private static Result measure(Socket main, Socket pinger, String command, int keys) throws Exception {
        boolean mset = command.equals("MSET");
        int arguments = mset ? keys / 2 * 2 : keys;
        ByteArrayOutputStream request = new ByteArrayOutputStream(keys * 15 + 64);
        request.writeBytes(("*" + (arguments + 1) + "\r\n$" + command.length() + "\r\n" + command + "\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < arguments; i++) {
            if (mset && i % 2 == 1) {
                request.writeBytes("$1\r\nv\r\n".getBytes(StandardCharsets.US_ASCII)); // the value it already has
                continue;
            }
            request.writeBytes("$8\r\n".getBytes(StandardCharsets.US_ASCII));
            request.writeBytes(key(mset ? i / 2 : i));
            request.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        byte[] bytes = request.toByteArray();
        byte[] head = command.equals("MGET") ? ("*" + keys + "\r\n").getBytes(StandardCharsets.US_ASCII)
                : mset ? "+OK\r\n".getBytes(StandardCharsets.US_ASCII)
                : (":" + keys + "\r\n").getBytes(StandardCharsets.US_ASCII);
        return measure(main, pinger, command, bytes, head, command.equals("MGET") ? 7L * keys : 0);
    }

    /** Sends {@code bytes} on {@code main}, reads {@code head} and {@code body} more bytes; {@code PING}s on {@code pinger}. */
    private static Result measure(Socket main, Socket pinger, String command, byte[] bytes, byte[] head, long body) throws Exception {
        long[] starts = new long[1 << 20];
        long[] ends = new long[1 << 20];
        int[] count = {0};
        AtomicBoolean pinging = new AtomicBoolean(true);
        AtomicBoolean pingFailed = new AtomicBoolean();
        Thread pings = Thread.ofPlatform().start(() -> {
            byte[] ping = "*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII);
            byte[] pong = new byte[7];
            try {
                OutputStream out = pinger.getOutputStream();
                InputStream in = pinger.getInputStream();
                while (pinging.get() && count[0] < starts.length) {
                    long t0 = System.nanoTime();
                    out.write(ping);
                    if (in.readNBytes(pong, 0, 7) != 7 || !new String(pong, StandardCharsets.US_ASCII).equals("+PONG\r\n")) {
                        throw new IOException("bad PING reply");
                    }
                    starts[count[0]] = t0;
                    ends[count[0]] = System.nanoTime();
                    count[0]++;
                }
            } catch (IOException e) {
                pingFailed.set(true);
                e.printStackTrace();
            }
        });
        Thread.sleep(200); // pings before the command, to compare
        long sendStart = System.nanoTime();
        main.getOutputStream().write(bytes);
        main.getOutputStream().flush();
        long sent = System.nanoTime();
        InputStream in = main.getInputStream();
        byte[] first = in.readNBytes(head.length);
        if (!Arrays.equals(first, head)) {
            throw new IOException(command + ": unexpected reply " + new String(first, StandardCharsets.ISO_8859_1));
        }
        if (command.equals("MGET")) {
            drain(in, body, "$1\r\nv\r\n".getBytes(StandardCharsets.US_ASCII));
        } else {
            skip(in, body);
        }
        long done = System.nanoTime();
        Thread.sleep(200);
        pinging.set(false);
        pings.join();
        if (pingFailed.get()) {
            throw new IOException("the PING connection failed");
        }
        long worst = 0;
        int during = 0;
        for (int i = 0; i < count[0]; i++) {
            if (ends[i] >= sendStart && starts[i] <= done) {
                during++;
                worst = Math.max(worst, ends[i] - starts[i]);
            }
        }
        return new Result(worst / 1e6, during, (done - sent) / 1e6);
    }
}
