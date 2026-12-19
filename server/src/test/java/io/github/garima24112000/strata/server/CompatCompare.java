package io.github.garima24112000.strata.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * scripts/compat.sh's comparison: starts a real redis-server and the production Strata server on
 * free ports, sends the same raw bytes to both, and compares the replies byte for byte, together
 * with how each connection ended. Every difference must be listed in the known-differences file
 * (each one documented in docs/compatibility.md); an unlisted difference, or a listed one that no
 * longer differs, fails the run.
 *
 * <p>Arguments: {@code --redis-server PATH --strata-classpath CP --known FILE --out DIR
 * [--server threads|event-loop]}. Strata's outcome of every case (its full reply bytes, escaped, and
 * how the connection ended) is also written to {@code DIR/strata-outcomes.txt}, so that
 * scripts/compat.sh can check that both connection layers answered every case the same.
 */
public final class CompatCompare {
    /** Replies are read until the connection ends or no byte arrives for this long. */
    private static final int QUIET_MS = 300;
    private static final int SHOWN = 400;

    private CompatCompare() {
    }

    /** One step of a case. */
    private sealed interface Step permits Send, Pause, HalfClose {
    }

    private record Send(byte[] bytes) implements Step {
    }

    private record Pause(int millis) implements Step {
    }

    private record HalfClose() implements Step {
    }

    private record Case(String name, String group, List<Step> steps) {
    }

    /** What one server did: the reply bytes and how the connection ended. */
    record Outcome(byte[] replies, String end) {
        boolean sameAs(Outcome o) {
            return java.util.Arrays.equals(replies, o.replies) && end.equals(o.end);
        }

        String show() {
            return "[" + escape(replies) + "] then " + end;
        }
    }

    // ---- the cases

    private static byte[] cmd(String... args) {
        return RespClient.command(args);
    }

    private static byte[] cmd(byte[]... args) {
        return RespClient.command(args);
    }

    private static byte[] raw(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static Case send(String group, String name, byte[]... parts) {
        return new Case(name, group, List.of(new Send(concat(parts))));
    }

    private static Case steps(String group, String name, Step... steps) {
        return new Case(name, group, List.of(steps));
    }

    /** Sends {@code bytes} one byte at a time with a short pause between bytes. */
    private static Step[] bytewise(byte[] bytes) {
        List<Step> out = new ArrayList<>();
        for (byte b : bytes) {
            out.add(new Send(new byte[] {b}));
            out.add(new Pause(2));
        }
        return out.toArray(new Step[0]);
    }

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        byte[] allBytes = new byte[256];
        for (int i = 0; i < 256; i++) {
            allBytes[i] = (byte) i;
        }
        String longArg = "x".repeat(200);

        // Supported commands
        c.add(send("commands", "ping", cmd("PING")));
        c.add(send("commands", "ping-message", cmd("PING", "hello world")));
        c.add(send("commands", "echo", cmd("ECHO", "hello world")));
        c.add(send("commands", "echo-empty", cmd("ECHO", "")));
        c.add(send("commands", "set-get", cmd("SET", "c1", "v"), cmd("GET", "c1")));
        c.add(send("commands", "get-missing", cmd("GET", "c2-missing")));
        c.add(send("commands", "set-overwrite", cmd("SET", "c3", "a"), cmd("SET", "c3", "bb"), cmd("GET", "c3")));
        c.add(send("commands", "del-several", cmd("SET", "c4a", "1"), cmd("SET", "c4b", "2"), cmd("DEL", "c4a", "c4b", "c4c"),
                cmd("DEL", "c4a")));
        c.add(send("commands", "del-repeated-key", cmd("SET", "c9", "1"), cmd("DEL", "c9", "c9")));
        c.add(send("commands", "exists-repeated", cmd("SET", "c5", "1"), cmd("EXISTS", "c5", "c5", "c5-missing")));
        c.add(send("commands", "binary-value", cmd("SET".getBytes(), "c6".getBytes(), allBytes), cmd("GET", "c6")));
        c.add(send("commands", "binary-key", cmd("SET".getBytes(), new byte[] {0, '\r', '\n', (byte) 0xff}, "v".getBytes()),
                cmd("GET".getBytes(), new byte[] {0, '\r', '\n', (byte) 0xff})));
        c.add(send("commands", "empty-key-and-value", cmd("SET", "", ""), cmd("GET", ""), cmd("EXISTS", ""), cmd("DEL", "")));
        c.add(send("commands", "mixed-case-names", cmd("set", "c7", "v"), cmd("gEt", "c7"), cmd("PiNg")));
        c.add(send("commands", "large-value", cmd("SET".getBytes(), "c8".getBytes(), new byte[1 << 20]), cmd("EXISTS", "c8")));

        // Errors
        c.add(send("errors", "unknown-no-args", cmd("FOO")));
        c.add(send("errors", "unknown-with-args", cmd("FOO", "a", "b")));
        c.add(send("errors", "unknown-many-args", cmd("FOO", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12")));
        c.add(send("errors", "unknown-long-arg", cmd("FOO", longArg)));
        c.add(send("errors", "unknown-long-name", cmd(longArg)));
        c.add(send("errors", "unknown-binary-arg", cmd("FOO".getBytes(), new byte[] {0, (byte) 0xff, '\r', '\n', '\'', '"', '\\'})));
        c.add(send("errors", "empty-command-name", cmd("")));
        c.add(send("errors", "arity-get", cmd("GET"), cmd("GET", "a", "b")));
        c.add(send("errors", "arity-set", cmd("SET"), cmd("SET", "a")));
        c.add(send("errors", "arity-del-exists", cmd("DEL"), cmd("EXISTS")));
        c.add(send("errors", "arity-echo", cmd("ECHO"), cmd("ECHO", "a", "b")));
        c.add(send("errors", "arity-ping", cmd("PING", "a", "b")));
        c.add(send("errors", "set-bad-option", cmd("SET", "e1", "v", "FOO")));
        c.add(send("errors", "set-ex", cmd("SET", "e2", "v", "EX", "100")));
        c.add(send("errors", "set-nx", cmd("SET", "e3", "v", "NX")));
        c.add(send("errors", "set-get-option", cmd("SET", "e4", "v", "GET")));
        c.add(send("errors", "error-then-more", cmd("GET"), cmd("PING")));

        // Inline commands
        c.add(send("inline", "inline-ping", raw("PING\r\n")));
        c.add(send("inline", "inline-set-get", raw("SET i1 v\r\nGET i1\r\n")));
        c.add(send("inline", "inline-lf-only", raw("PING\nECHO a\n")));
        c.add(send("inline", "inline-double-quotes", raw("SET \"i 2\" \"a\\x41\\n\\\"\"\r\nGET \"i 2\"\r\n")));
        c.add(send("inline", "inline-single-quotes", raw("ECHO 'a\\'b \"c'\r\n")));
        c.add(send("inline", "inline-unbalanced-quotes", raw("ECHO \"abc\r\n")));
        c.add(send("inline", "inline-quote-then-text", raw("ECHO \"a\"b\r\n")));
        c.add(send("inline", "inline-empty-lines", raw("\r\n\r\nPING\r\n\n")));
        c.add(send("inline", "inline-blank-line", raw("   \r\nPING\r\n")));
        c.add(send("inline", "inline-extra-spaces", raw("   ECHO    a   b  \r\n")));
        c.add(send("inline", "inline-tab-separated", raw("ECHO\ta\r\n")));
        c.add(send("inline", "inline-unknown", raw("FOO a b\r\n")));
        c.add(send("inline", "inline-nul", raw("ECHO a\u0000b\r\n")));
        c.add(send("inline", "inline-too-long", raw("ECHO " + "a".repeat(70_000))));
        c.add(send("inline", "inline-cr-in-middle", raw("ECHO a\rb\r\n")));
        c.add(send("inline", "inline-post", raw("POST / HTTP/1.1\r\nHost: example\r\n\r\nPING\r\n")));
        c.add(send("inline", "inline-host", raw("Host: example\r\nPING\r\n")));
        c.add(send("inline", "array-post", cmd("POST", "/"), cmd("PING")));

        // Pipelines
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        for (int i = 0; i < 50; i++) {
            pipeline.writeBytes(cmd("SET", "p" + i, "v" + i));
            pipeline.writeBytes(cmd("GET", "p" + i));
        }
        c.add(send("pipelines", "pipeline-100", pipeline.toByteArray()));
        c.add(send("pipelines", "pipeline-inline-and-array", raw("PING\r\n"), cmd("ECHO", "x"), raw("ECHO y\r\n")));
        c.add(send("pipelines", "pipeline-with-errors", cmd("SET", "p-e", "1"), cmd("FOO"), cmd("GET", "p-e"), cmd("GET")));

        // Split input
        c.add(steps("split", "split-bytewise-array", bytewise(concat(cmd("SET", "s1", "v"), cmd("GET", "s1")))));
        c.add(steps("split", "split-bytewise-inline", bytewise(raw("ECHO hello\r\n"))));
        byte[] set = cmd("SET", "s2", "a value split in the middle");
        c.add(steps("split", "split-mid-bulk", new Send(java.util.Arrays.copyOf(set, 20)), new Pause(100),
                new Send(java.util.Arrays.copyOfRange(set, 20, set.length)), new Send(cmd("GET", "s2"))));
        c.add(steps("split", "split-between-cr-and-lf", new Send(raw("PING\r")), new Pause(100), new Send(raw("\n"))));

        // Half-close
        c.add(steps("half-close", "halfclose-set-get", new Send(concat(cmd("SET", "h1", "v"), cmd("GET", "h1"))), new HalfClose()));
        c.add(steps("half-close", "halfclose-partial-command",
                new Send(concat(cmd("SET", "h2", "v"), raw("*2\r\n$3\r\nGE"))), new HalfClose()));
        c.add(steps("half-close", "halfclose-partial-inline", new Send(raw("PING\r\nECHO ab")), new HalfClose()));
        c.add(steps("half-close", "halfclose-at-once", new HalfClose()));
        c.add(steps("half-close", "halfclose-large-reply",
                new Send(concat(cmd("SET".getBytes(), "h3".getBytes(), new byte[4 << 20]), cmd("GET", "h3"), cmd("GET", "h3"))),
                new HalfClose()));

        // QUIT
        c.add(send("quit", "quit", cmd("QUIT")));
        c.add(send("quit", "quit-then-more", cmd("PING"), cmd("QUIT"), cmd("PING")));
        c.add(send("quit", "quit-with-args", cmd("QUIT", "now", "please")));
        c.add(send("quit", "quit-inline", raw("QUIT\r\nPING\r\n")));

        // Protocol errors
        c.add(send("protocol-errors", "proto-negative-bulk-length", cmd("SET", "x1", "v"), raw("*1\r\n$-1\r\n")));
        c.add(send("protocol-errors", "proto-bad-multibulk-length", raw("*x\r\n")));
        c.add(send("protocol-errors", "proto-bad-bulk-length", raw("*1\r\n$x\r\n")));
        c.add(send("protocol-errors", "proto-integer-element", raw("*1\r\n:1\r\n")));
        c.add(send("protocol-errors", "proto-simple-string-element", raw("*1\r\n+PING\r\n")));
        c.add(send("protocol-errors", "proto-multibulk-too-long", raw("*1048577\r\n")));
        c.add(send("protocol-errors", "proto-multibulk-int-max", raw("*2147483648\r\n")));
        c.add(send("protocol-errors", "proto-bulk-over-512mb", raw("*1\r\n$536870913\r\n")));
        c.add(send("protocol-errors", "proto-bulk-over-64mib", raw("*1\r\n$67108865\r\n")));
        c.add(send("protocol-errors", "proto-empty-and-null-arrays", raw("*0\r\n*-1\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-bulk-without-crlf", raw("*1\r\n$4\r\nPINGxx*1\r\n$4\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-cr-without-lf-in-header", raw("*1\rx\n$4\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-negative-multibulk", raw("*-5\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-plus-sign-length", raw("*+1\r\n$4\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-leading-zero-length", raw("*01\r\n$04\r\nPING\r\n")));
        c.add(send("protocol-errors", "proto-error-after-pipeline", cmd("SET", "x2", "v"), cmd("GET", "x2"), raw("*1\r\n$-1\r\n"),
                cmd("PING")));
        return c;
    }

    // ---- running

    static Outcome run(InetSocketAddress server, Case c) throws IOException, InterruptedException {
        try (Socket s = new Socket()) {
            s.connect(server, 5_000);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            String writeFailure = null;
            for (Step step : c.steps()) {
                switch (step) {
                    case Send send -> {
                        if (writeFailure == null) {
                            try {
                                out.write(send.bytes());
                                out.flush();
                            } catch (IOException e) {
                                writeFailure = "write failed";
                            }
                        }
                    }
                    case Pause pause -> Thread.sleep(pause.millis());
                    case HalfClose ignored -> s.shutdownOutput();
                }
            }
            s.setSoTimeout(QUIET_MS);
            byte[] buf = new byte[1 << 16];
            String end;
            while (true) {
                try {
                    int n = in.read(buf);
                    if (n < 0) {
                        end = "closed";
                        break;
                    }
                    got.write(buf, 0, n);
                } catch (SocketTimeoutException e) {
                    end = "open";
                    break;
                } catch (IOException e) {
                    end = "reset";
                    break;
                }
            }
            return new Outcome(got.toByteArray(), writeFailure == null ? end : end + " (" + writeFailure + ")");
        }
    }

    static String escape(byte[] bytes) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            if (b.length() > SHOWN) {
                b.append("...(").append(bytes.length).append(" bytes)");
                break;
            }
            int x = bytes[i] & 0xff;
            switch (x) {
                case '\r' -> b.append("\\r");
                case '\n' -> b.append("\\n");
                case '\\' -> b.append("\\\\");
                default -> {
                    if (x >= 0x20 && x < 0x7f) {
                        b.append((char) x);
                    } else {
                        b.append(String.format("\\x%02x", x));
                    }
                }
            }
        }
        return b.toString();
    }

    // ---- servers

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static void awaitListening(InetSocketAddress address, Process p, String name) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < end) {
            if (!p.isAlive()) {
                throw new IllegalStateException(name + " exited with status " + p.exitValue());
            }
            try (Socket s = new Socket()) {
                s.connect(address, 500);
                return;
            } catch (IOException notYet) {
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException(name + " did not start listening on " + address);
    }

    private static void stop(Process p) throws InterruptedException {
        if (p == null) {
            return;
        }
        p.destroy();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
    }

    private static Map<String, String> readKnown(Path file) throws IOException {
        Map<String, String> known = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\t", 2);
            known.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        return known;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            opts.put(args[i], args[i + 1]);
        }
        String redisServer = opts.get("--redis-server");
        String server = opts.getOrDefault("--server", "threads");
        ServerConfig.Layer layer = switch (server) {
            case "threads" -> ServerConfig.Layer.THREADS;
            case "event-loop" -> ServerConfig.Layer.EVENT_LOOP;
            default -> throw new IllegalArgumentException("--server threads or event-loop: " + server);
        };
        String classpath = opts.get("--strata-classpath");
        Path knownFile = Path.of(opts.get("--known"));
        Path outDir = Path.of(opts.get("--out"));
        if (redisServer == null || classpath == null) {
            System.err.println("compat: --redis-server and --strata-classpath are required");
            System.exit(2);
        }
        Files.createDirectories(outDir);
        Map<String, String> known = readKnown(knownFile);

        int redisPort = freePort();
        int strataPort = freePort();
        Process redis = null;
        Process strata = null;
        int status;
        try {
            redis = new ProcessBuilder(redisServer, "--port", String.valueOf(redisPort), "--bind", "127.0.0.1", "--save", "",
                    "--appendonly", "no", "--daemonize", "no")
                    .redirectErrorStream(true).redirectOutput(outDir.resolve("redis-server.log").toFile()).start();
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            strata = new ProcessBuilder(java, "-cp", classpath, "io.github.garima24112000.strata.server.Main", "--port",
                    String.valueOf(strataPort), "--server", server)
                    .redirectErrorStream(true).redirectOutput(outDir.resolve("strata.log").toFile()).start();
            InetSocketAddress redisAddress = new InetSocketAddress("127.0.0.1", redisPort);
            InetSocketAddress strataAddress = new InetSocketAddress("127.0.0.1", strataPort);
            awaitListening(redisAddress, redis, "redis-server");
            awaitListening(strataAddress, strata, "Strata");
            List<Result> results = new ArrayList<>(runCases(redisAddress, strataAddress));
            results.add(maxClients(redisServer, outDir, layer));
            writeOutcomes(results, outDir.resolve("strata-outcomes.txt"));
            System.out.println("compat: Strata's connection layer: " + server);
            status = compare(results, known);
        } finally {
            stop(strata);
            stop(redis);
        }
        System.exit(status);
    }

    /** One compared case: what each server did. */
    record Result(String group, String name, Outcome redis, Outcome strata) {
    }

    static List<Result> runCases(InetSocketAddress redis, InetSocketAddress strata) throws Exception {
        List<Result> results = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Case c : cases()) {
            if (!names.add(c.name())) {
                throw new IllegalStateException("duplicate case name " + c.name());
            }
            results.add(new Result(c.group(), c.name(), run(redis, c), run(strata, c)));
        }
        return results;
    }

    /**
     * The reply to a connection beyond the limit: a second redis-server with {@code --maxclients 1}
     * against a Strata server (in this process) with a limit of 1 connection.
     */
    static Result maxClients(String redisServer, Path outDir, ServerConfig.Layer layer) throws Exception {
        int port = freePort();
        Process redis = new ProcessBuilder(redisServer, "--port", String.valueOf(port), "--bind", "127.0.0.1", "--save", "",
                "--appendonly", "no", "--maxclients", "1")
                .redirectErrorStream(true).redirectOutput(outDir.resolve("redis-server-maxclients.log").toFile()).start();
        try {
            InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
            awaitListening(address, redis, "redis-server --maxclients 1");
            Outcome r = beyondTheLimit(address);
            try (TestServer t = new TestServer(ServerConfig.defaults().withMaxConnections(1),
                    io.github.garima24112000.strata.engine.ControllableCommitStage.running(), ReplyObserver.NONE, layer)) {
                return new Result("errors", "max-clients-reached", r, beyondTheLimit(t.server.address()));
            }
        } finally {
            stop(redis);
        }
    }

    private static Outcome beyondTheLimit(InetSocketAddress address) throws Exception {
        try (Socket first = new Socket()) {
            first.connect(address, 5_000);
            first.getOutputStream().write(cmd("PING"));
            first.setSoTimeout(5_000);
            byte[] pong = first.getInputStream().readNBytes(7); // the first connection is registered
            if (!"+PONG\r\n".equals(new String(pong, StandardCharsets.ISO_8859_1))) {
                throw new IllegalStateException("first connection got " + escape(pong));
            }
            // Nothing is sent on the refused connection: a close with unread input would be a reset
            // on either server, depending on timing.
            return run(address, new Case("max-clients-reached", "errors", List.of()));
        }
    }

    /** One line per case: its name, Strata's full reply bytes (escaped, never cut) and how it ended. */
    private static void writeOutcomes(List<Result> results, Path file) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Result r : results) {
            b.append(r.name()).append('\t').append(java.util.HexFormat.of().formatHex(r.strata().replies())).append('\t')
                    .append(r.strata().end()).append('\n');
        }
        Files.writeString(file, b.toString());
    }

    private static int compare(List<Result> results, Map<String, String> known) {
        Set<String> names = new LinkedHashSet<>();
        for (Result x : results) {
            names.add(x.name());
        }
        List<String> unlisted = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        List<String> report = new ArrayList<>();
        int same = 0;
        for (Result c : results) {
            Outcome r = c.redis();
            Outcome s = c.strata();
            boolean equal = r.sameAs(s);
            if (equal) {
                same++;
                if (known.containsKey(c.name())) {
                    stale.add(c.name());
                }
                report.add(String.format("same       %-16s %s", c.group(), c.name()));
            } else {
                boolean listed = known.containsKey(c.name());
                if (!listed) {
                    unlisted.add(c.name());
                }
                report.add(String.format("%-10s %-16s %s%n             redis:  %s%n             strata: %s%s",
                        listed ? "DIFFERENT" : "UNLISTED", c.group(), c.name(), r.show(), s.show(),
                        listed ? "\n             why:    " + known.get(c.name()) : ""));
            }
        }
        for (String name : known.keySet()) {
            if (!names.contains(name)) {
                stale.add(name + " (no such case)");
            }
        }
        report.forEach(System.out::println);
        int different = results.size() - same;
        System.out.println();
        System.out.println("compat: " + results.size() + " cases, " + same + " the same, " + different + " different ("
                + (different - unlisted.size()) + " listed in the known differences, " + unlisted.size() + " not listed)");
        if (!unlisted.isEmpty()) {
            System.out.println("compat: FAIL: differences not listed (fix each, or document it in docs/compatibility.md "
                    + "and list it): " + unlisted);
        }
        if (!stale.isEmpty()) {
            System.out.println("compat: FAIL: listed as different but now the same (remove from the list and the docs): " + stale);
        }
        if (unlisted.isEmpty() && stale.isEmpty()) {
            System.out.println("compat: PASS");
            return 0;
        }
        return 1;
    }
}
