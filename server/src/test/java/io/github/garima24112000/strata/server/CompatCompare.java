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
import java.util.stream.Stream;

/**
 * scripts/compat.sh's comparison: starts a real redis-server and the production Strata server on
 * free ports, sends the same raw bytes to both, and compares the replies byte for byte, together
 * with how each connection ended. Every difference must be listed in the known-differences file
 * (each one documented in docs/compatibility.md); an unlisted difference, or a listed one that no
 * longer differs, fails the run.
 *
 * <p>Arguments: {@code --redis-server PATH --strata-classpath CP --known FILE --out DIR
 * --server threads|event-loop} (required: the run names its connection layer). Strata's outcome of every case (its full reply bytes, escaped, and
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

    /**
     * One case. Integer replies within [rangeLow, rangeHigh] are compared by range, not by value
     * (ADR-009, section 10: a PTTL depends on the milliseconds that passed); an empty range (low
     * above high) compares every byte.
     */
    private record Case(String name, String group, List<Step> steps, long rangeLow, long rangeHigh, boolean pairs) {
        Case(String name, String group, List<Step> steps) {
            this(name, group, steps, 1, 0, false);
        }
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

    /** As {@link #send}; integer replies within [low, high] are compared by range (ADR-009, section 10). */
    private static Case ranged(String group, String name, long low, long high, byte[]... parts) {
        return new Case(name, group, List.of(new Send(concat(parts))), low, high, false);
    }

    /**
     * As {@link #send}; every array reply is compared as a set of pairs: {@code HGETALL}'s order is not defined
     * (ADR-010, section 5). Only for cases whose array replies are all {@code HGETALL}'s.
     */
    private static Case pairs(String group, String name, byte[]... parts) {
        return new Case(name, group, List.of(new Send(concat(parts))), 1, 0, true);
    }

    /** The replies with the pairs of each array of bulk strings sorted by their bytes; nothing is dropped. */
    static byte[] withSortedPairs(byte[] replies) {
        String text = new String(replies, StandardCharsets.ISO_8859_1); // one char per byte
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (at < text.length()) {
            int end = replyEnd(text, at);
            if (text.charAt(at) != '*') {
                out.append(text, at, end);
                at = end;
                continue;
            }
            int n = Integer.parseInt(text.substring(at + 1, end - 2));
            out.append(text, at, end);
            at = end;
            if (n % 2 != 0) {
                throw new IllegalStateException("an array of " + n + " elements is not a set of pairs");
            }
            List<String> sorted = new ArrayList<>();
            for (int i = 0; i < n / 2; i++) {
                int value = replyEnd(text, at);
                int next = replyEnd(text, value);
                sorted.add(text.substring(at, next));
                at = next;
            }
            sorted.sort(null);
            sorted.forEach(out::append);
        }
        return out.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Where the bulk string or the line that starts at {@code at} ends (for an array, its header line). */
    private static int replyEnd(String text, int at) {
        int line = text.indexOf("\r\n", at) + 2;
        if (line < 2) {
            throw new IllegalStateException("a cut reply at " + at);
        }
        return text.charAt(at) == '$' && text.charAt(at + 1) != '-'
                ? line + Integer.parseInt(text.substring(at + 1, line - 2)) + 2 : line;
    }

    private static final java.util.regex.Pattern INTEGER_REPLY = java.util.regex.Pattern.compile(":(-?[0-9]+)\r\n");

    /** Replaces each integer reply within the case's range by {@code :in[low,high]}; other bytes are kept. */
    static Outcome normalized(Case c, Outcome o) {
        if (c.pairs()) {
            return new Outcome(withSortedPairs(o.replies()), o.end());
        }
        if (c.rangeLow() > c.rangeHigh()) {
            return o;
        }
        String text = new String(o.replies(), StandardCharsets.ISO_8859_1);
        java.util.regex.Matcher m = INTEGER_REPLY.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            long v = Long.parseLong(m.group(1));
            String replacement = v >= c.rangeLow() && v <= c.rangeHigh()
                    ? ":in[" + c.rangeLow() + "," + c.rangeHigh() + "]\r\n" : m.group();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return new Outcome(out.toString().getBytes(StandardCharsets.ISO_8859_1), o.end());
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

        keyspaceCases(c); // first: they count keys, and later cases leave different keys (refused options)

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
        c.add(send("expiry", "set-ex", cmd("SET", "e2", "v", "EX", "100")));
        c.add(send("expiry", "set-nx", cmd("SET", "e3", "v", "NX")));
        c.add(send("errors", "set-get-option", cmd("SET", "e4", "v", "GET")));
        c.add(send("errors", "set-ifeq", cmd("SET", "e5", "v"), cmd("SET", "e5", "w", "IFEQ", "v"), cmd("GET", "e5")));
        c.add(send("errors", "error-then-more", cmd("GET"), cmd("PING")));

        expiryCases(c);
        counterAndMgetCases(c);
        listCases(c);
        hashCases(c);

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

    /**
     * ADR-009, sections 5 and 10: the rows of the SET, EXPIRE, TTL and PERSIST tables that do not
     * depend on time, TTLs only where rounding absorbs the delay (well under 200 ms here), PTTL by
     * range, expiries that must have happened after a 50 ms pause, overflow far from the
     * time-dependent boundary, and the options Strata refuses (listed differences).
     */
    /** Every case and the text it sends, in capitals, for CompatibilityMatrixTest. */
    static Map<String, String> sentByCase() {
        Map<String, String> sent = new LinkedHashMap<>();
        for (Case c : cases()) {
            StringBuilder text = new StringBuilder();
            for (Step step : c.steps()) {
                if (step instanceof Send s) {
                    text.append(new String(s.bytes(), StandardCharsets.ISO_8859_1)).append('\n');
                }
            }
            sent.put(c.name(), text.toString().toUpperCase(java.util.Locale.ROOT));
        }
        sent.put("max-clients-reached", "PING");
        return sent;
    }

    /**
     * DBSIZE and INFO. Each case removes its keys. An expired key that is not removed yet counts on both
     * servers, but for how long depends on their timing, so the case waits until both have removed it.
     */
    private static void keyspaceCases(List<Case> c) {
        String g = "keyspace";
        c.add(send(g, "dbsize", cmd("DBSIZE"), cmd("SET", "d1", "v"), cmd("SET", "d1", "w"), cmd("RPUSH", "d2", "a", "b"),
                cmd("HSET", "d3", "f", "1", "g", "2"), cmd("DBSIZE"), cmd("LPOP", "d2", "2"), cmd("DBSIZE"), cmd("DEL", "d1", "d3"),
                cmd("dbsize")));
        c.add(steps(g, "dbsize-after-expiry", new Send(concat(cmd("SET", "d4", "v", "PX", "1"), cmd("SET", "d5", "v"))),
                new Pause(1_000), new Send(concat(cmd("DBSIZE"), cmd("DEL", "d5"), cmd("DBSIZE")))));
        c.add(send(g, "dbsize-arity", cmd("DBSIZE", "x")));
        c.add(send(g, "info-unknown-section", cmd("INFO", "nosuchsection"), cmd("INFO", ""), cmd("INFO", "a", "b")));
        c.add(send(g, "info-keyspace-empty", cmd("INFO", "keyspace"), cmd("info", "KEYSPACE", "keyspace")));
        c.add(send(g, "info-keyspace", cmd("SET", "d6", "v"), cmd("INFO", "keyspace"), cmd("DEL", "d6")));
        c.add(send(g, "info-replication", cmd("INFO", "replication")));
    }

    private static void expiryCases(List<Case> c) {
        String g = "expiry";
        c.add(send(g, "set-ex-then-ttl", cmd("SET", "t1", "v", "EX", "1000"), cmd("TTL", "t1")));
        c.add(send(g, "set-px-then-ttl-rounds", cmd("SET", "t2", "v", "PX", "1700"), cmd("TTL", "t2"),
                cmd("SET", "t2b", "v", "PX", "2300"), cmd("TTL", "t2b")));
        c.add(ranged(g, "set-px-then-pttl", 99_000, 100_000, cmd("SET", "t3", "v", "PX", "100000"), cmd("PTTL", "t3")));
        c.add(send(g, "plain-set-clears-ttl", cmd("SET", "t4", "v", "EX", "100"), cmd("SET", "t4", "v2"), cmd("TTL", "t4")));
        c.add(send(g, "set-xx-clears-ttl", cmd("SET", "t5", "v", "EX", "100"), cmd("SET", "t5", "v2", "XX"), cmd("TTL", "t5"),
                cmd("GET", "t5")));
        c.add(send(g, "set-nx-on-live-key", cmd("SET", "t6", "v"), cmd("SET", "t6", "w", "NX"), cmd("GET", "t6")));
        c.add(send(g, "set-xx-on-absent-key", cmd("SET", "t7", "v", "XX"), cmd("EXISTS", "t7")));
        c.add(send(g, "set-options-any-order-any-case", cmd("SET", "t8", "v", "NX", "EX", "10"), cmd("TTL", "t8"),
                cmd("SET", "t8b", "v", "ex", "10", "nx"), cmd("TTL", "t8b"), cmd("SET", "t8c", "v", "Px", "10000", "xX")));
        c.add(send(g, "set-repeated-options", cmd("SET", "t9", "v", "NX", "NX"), cmd("SET", "t9", "v", "XX", "XX"),
                cmd("SET", "t9b", "v", "EX", "10", "EX", "20"), cmd("TTL", "t9b")));
        c.add(steps(g, "set-nx-on-expired-key", new Send(cmd("SET", "t10", "v", "PX", "1")), new Pause(50),
                new Send(concat(cmd("SET", "t10", "w", "NX"), cmd("TTL", "t10"), cmd("GET", "t10")))));
        c.add(steps(g, "expired-key-is-gone", new Send(cmd("SET", "t11", "v", "PX", "1")), new Pause(50),
                new Send(concat(cmd("GET", "t11"), cmd("EXISTS", "t11"), cmd("TTL", "t11"), cmd("PTTL", "t11")))));
        c.add(send(g, "ttl-absent-and-no-expiry", cmd("TTL", "t12"), cmd("PTTL", "t12"), cmd("SET", "t12", "v"), cmd("TTL", "t12"),
                cmd("PTTL", "t12")));
        c.add(send(g, "expire-live-and-absent", cmd("SET", "t13", "v"), cmd("EXPIRE", "t13", "100"), cmd("TTL", "t13"),
                cmd("EXPIRE", "t13-absent", "100"), cmd("PEXPIRE", "t13", "2700"), cmd("TTL", "t13")));
        c.add(send(g, "expire-replaces-ttl", cmd("SET", "t14", "v", "EX", "100"), cmd("EXPIRE", "t14", "500"), cmd("TTL", "t14")));
        c.add(send(g, "expire-zero-or-negative-deletes", cmd("SET", "t15a", "v"), cmd("EXPIRE", "t15a", "0"), cmd("EXISTS", "t15a"),
                cmd("SET", "t15b", "v"), cmd("EXPIRE", "t15b", "-5"), cmd("GET", "t15b"), cmd("SET", "t15c", "v"),
                cmd("PEXPIRE", "t15c", "0"), cmd("EXISTS", "t15c")));
        c.add(send(g, "expire-most-negative-accepted", cmd("SET", "t16a", "v"), cmd("EXPIRE", "t16a", "-9223372036854775"),
                cmd("EXISTS", "t16a"), cmd("SET", "t16b", "v"), cmd("PEXPIRE", "t16b", "-9223372036854775808"),
                cmd("EXISTS", "t16b")));
        c.add(send(g, "persist", cmd("SET", "t17", "v", "EX", "100"), cmd("PERSIST", "t17"), cmd("TTL", "t17"),
                cmd("PERSIST", "t17"), cmd("PERSIST", "t17-absent")));
        c.add(send(g, "get-keeps-ttl", cmd("SET", "t18", "v", "EX", "100"), cmd("GET", "t18"), cmd("TTL", "t18")));
        c.add(send(g, "set-large-ex-accepted", cmd("SET", "t19", "v", "EX", "9223370000000"), cmd("EXISTS", "t19")));
        // Errors, in Redis's order of checks.
        c.add(send(g, "set-syntax-errors", cmd("SET", "t20", "v", "NX", "XX"), cmd("SET", "t20", "v", "EX", "10", "PX", "10"),
                cmd("SET", "t20", "v", "EX"), cmd("SET", "t20", "v", "PX"), cmd("SET", "t20", "v", "EX", "abc", "NX", "XX"),
                cmd("SET", "t20", "v", "EX", "0", "FOO"), cmd("EXISTS", "t20")));
        c.add(send(g, "set-not-an-integer", cmd("SET", "t21", "v", "EX", "abc"), cmd("SET", "t21", "v", "EX", "1.5"),
                cmd("SET", "t21", "v", "EX", "+10"), cmd("SET", "t21", "v", "EX", "010"), cmd("SET", "t21", "v", "EX", " 10"),
                cmd("SET", "t21", "v", "EX", "-0"), cmd("SET", "t21", "v", "PX", "9223372036854775808"), cmd("EXISTS", "t21")));
        c.add(send(g, "set-invalid-expire-time", cmd("SET", "t22", "v", "EX", "0"), cmd("SET", "t22", "v", "EX", "-1"),
                cmd("SET", "t22", "v", "PX", "0"), cmd("SET", "t22", "v", "EX", "9223372036854775"),
                cmd("SET", "t22", "v", "PX", "9223372036854775807"), cmd("EXISTS", "t22")));
        c.add(send(g, "expire-errors", cmd("SET", "t23", "v"), cmd("EXPIRE", "t23-absent", "abc"), cmd("EXPIRE", "t23", "007"),
                cmd("EXPIRE", "t23-absent", "10", "FOO"), cmd("EXPIRE", "t23", "1", "2", "3"),
                cmd("EXPIRE", "t23", "9223372036854775"), cmd("EXPIRE", "t23", "-9223372036854776"),
                cmd("EXPIRE", "t23", "-9223372036854775808"), cmd("PEXPIRE", "t23", "9223372036854775807"), cmd("TTL", "t23")));
        c.add(send(g, "expiry-arity", cmd("EXPIRE", "t24"), cmd("PEXPIRE", "t24"), cmd("TTL"), cmd("TTL", "a", "b"), cmd("PTTL"),
                cmd("PERSIST"), cmd("PERSIST", "a", "b")));
        // Refused on purpose (listed differences).
        c.add(send(g, "set-keepttl", cmd("SET", "t25", "v", "KEEPTTL")));
        c.add(send(g, "set-exat-pxat", cmd("SET", "t26", "v", "EXAT", "9999999999"), cmd("SET", "t26", "v", "PXAT", "9999999999999")));
        c.add(send(g, "expire-nx-xx-gt-lt", cmd("SET", "t27", "v"), cmd("EXPIRE", "t27", "10", "NX"),
                cmd("PEXPIRE", "t27", "10", "gt"), cmd("EXPIRE", "t27", "10", "XX", "LT")));
    }

    /**
     * ADR-009, sections 6 and 7: the rows about counters and MGET that do not depend on time (TTLs
     * only where rounding absorbs the delay; an expired key after a 50 ms pause), and DECRBY, which
     * stays unknown (question Q11; a listed difference).
     */
    private static void counterAndMgetCases(List<Case> c) {
        String g = "counters";
        c.add(send(g, "counter-absent-counts-from-zero", cmd("INCR", "n1"), cmd("DECR", "n1b"), cmd("INCRBY", "n1c", "7"),
                cmd("GET", "n1"), cmd("GET", "n1b"), cmd("GET", "n1c"), cmd("TTL", "n1")));
        c.add(send(g, "counter-reply-and-digits", cmd("SET", "n2", "5"), cmd("INCR", "n2"), cmd("DECR", "n2"),
                cmd("INCRBY", "n2", "-10"), cmd("GET", "n2"), cmd("INCRBY", "n2", "-9223372036854775803"), cmd("GET", "n2")));
        List<byte[]> notIntegers = new ArrayList<>();
        int i = 0;
        for (String value : List.of("007", " 1", "1 ", "+1", "-0", "", "-", "1e3", "0x10", "1.0", "1\n", "abc",
                "9223372036854775808", "-9223372036854775809", "12345678901234567890123")) {
            String key = "n3-" + i++;
            notIntegers.add(cmd("SET", key, value));
            notIntegers.add(cmd("INCR", key));
            notIntegers.add(cmd("GET", key));
        }
        c.add(send(g, "counter-stored-value-not-an-integer", notIntegers.toArray(byte[][]::new)));
        c.add(send(g, "counter-increment-not-an-integer", cmd("INCRBY", "n4", "abc"), cmd("INCRBY", "n4", "+1"),
                cmd("INCRBY", "n4", "007"), cmd("INCRBY", "n4", "-0"), cmd("INCRBY", "n4", "1.5"), cmd("INCRBY", "n4", " 1"),
                cmd("INCRBY", "n4", ""), cmd("INCRBY", "n4", "9223372036854775808"), cmd("INCRBY", "n4", "-9223372036854775809"),
                cmd("EXISTS", "n4"), cmd("SET", "n4", "abc"), cmd("INCRBY", "n4", "x")));
        c.add(send(g, "counter-overflow-at-both-ends", cmd("SET", "n5a", "9223372036854775807"), cmd("INCR", "n5a"),
                cmd("INCRBY", "n5a", "1"), cmd("GET", "n5a"), cmd("SET", "n5b", "-9223372036854775808"), cmd("DECR", "n5b"),
                cmd("INCRBY", "n5b", "-1"), cmd("GET", "n5b"), cmd("SET", "n5c", "-1"),
                cmd("INCRBY", "n5c", "-9223372036854775808"), cmd("GET", "n5c"), cmd("INCRBY", "n5d", "9223372036854775807"),
                cmd("INCR", "n5d")));
        c.add(send(g, "counter-incrby-zero-by-most-negative", cmd("SET", "n6", "0"), cmd("INCRBY", "n6", "-9223372036854775808"),
                cmd("GET", "n6")));
        c.add(send(g, "counter-keeps-ttl", cmd("SET", "n7", "5", "EX", "100"), cmd("INCR", "n7"), cmd("TTL", "n7"),
                cmd("INCRBY", "n7", "-10"), cmd("DECR", "n7"), cmd("TTL", "n7"), cmd("GET", "n7")));
        c.add(steps(g, "counter-on-expired-key-starts-at-zero", new Send(cmd("SET", "n8", "5", "PX", "1")), new Pause(50),
                new Send(concat(cmd("INCR", "n8"), cmd("TTL", "n8"), cmd("GET", "n8")))));
        c.add(send(g, "counter-arity", cmd("INCR"), cmd("INCR", "a", "b"), cmd("DECR"), cmd("DECR", "a", "b"),
                cmd("INCRBY", "a"), cmd("INCRBY", "a", "1", "2"), cmd("INCRBY")));
        c.add(send(g, "decrby-unknown", cmd("DECRBY", "n9", "1")));

        g = "mget";
        c.add(send(g, "mget-values-and-nils", cmd("SET", "m1a", "1"), cmd("SET", "m1b", ""), cmd("MGET", "m1a", "m1-missing", "m1b")));
        c.add(send(g, "mget-repeated-key", cmd("SET", "m2", "v"), cmd("MGET", "m2", "m2", "m2-missing", "m2")));
        c.add(send(g, "mget-one-missing-key", cmd("MGET", "m3-missing")));
        c.add(steps(g, "mget-expired-key-is-nil", new Send(concat(cmd("SET", "m4a", "v", "PX", "1"), cmd("SET", "m4b", "w"))),
                new Pause(50), new Send(cmd("MGET", "m4a", "m4b", "m4a"))));
        c.add(send(g, "mget-arity", cmd("MGET"), cmd("PING")));
        c.add(send(g, "mget-binary-and-large", cmd("SET".getBytes(), "m5a".getBytes(), new byte[] {0, '\r', '\n', (byte) 0xff}),
                cmd("SET".getBytes(), "m5b".getBytes(), new byte[1 << 20]), cmd("MGET", "m5a", "m5b", "m5b", "m5a")));
        List<String> many = new ArrayList<>(List.of("MGET"));
        for (int k = 0; k < 2_000; k++) {
            many.add(k % 3 == 0 ? "m1a" : "m6-missing-" + k);
        }
        c.add(send(g, "mget-two-thousand-keys", cmd("SET", "m1a", "1"), cmd(many.toArray(String[]::new))));
        c.add(send(g, "mget-counter-value", cmd("INCRBY", "m7", "42"), cmd("MGET", "m7")));

        g = "mset";
        c.add(send(g, "mset-sets-every-key", cmd("MSET", "s1a", "1", "s1b", "2"), cmd("MGET", "s1a", "s1b"),
                cmd("mset", "s1a", "3"), cmd("GET", "s1a")));
        c.add(send(g, "mset-repeated-key-takes-last", cmd("MSET", "s2x", "1", "s2y", "2", "s2x", "3"),
                cmd("MGET", "s2x", "s2y", "s2x")));
        c.add(send(g, "mset-arity", cmd("MSET"), cmd("MSET", "s3a"), cmd("MSET", "s3a", "1", "s3b"), cmd("EXISTS", "s3a", "s3b"),
                cmd("PING")));
        c.add(send(g, "mset-clears-ttl", cmd("SET", "s4", "v", "EX", "100"), cmd("SET", "s4b", "v", "EX", "100"),
                cmd("MSET", "s4", "w"), cmd("TTL", "s4"), cmd("TTL", "s4b"), cmd("GET", "s4")));
        c.add(send(g, "mset-then-counter", cmd("MSET", "s5a", "41", "s5b", "x"), cmd("INCR", "s5a"), cmd("INCR", "s5b"),
                cmd("MGET", "s5a", "s5b")));
        c.add(send(g, "mset-binary-and-large", cmd("MSET".getBytes(), "s6a".getBytes(), new byte[] {0, '\r', '\n', (byte) 0xff},
                "s6b".getBytes(), new byte[1 << 20], "s6c".getBytes(), new byte[0]), cmd("MGET", "s6a", "s6b", "s6c")));
        List<String> pairs = new ArrayList<>(List.of("MSET"));
        for (int k = 0; k < 2_000; k++) {
            pairs.add("s7-" + (k % 500));
            pairs.add(Integer.toString(k));
        }
        c.add(send(g, "mset-two-thousand-pairs", cmd(pairs.toArray(String[]::new)), cmd("MGET", "s7-0", "s7-499", "s7-250"),
                cmd("EXISTS", "s7-0", "s7-1", "s7-499", "s7-500")));
    }

    /**
     * ADR-010, section 5: every row about lists and about keys of another type. TTLs only where
     * rounding absorbs the delay; an expired key after a 50 ms pause.
     */
    private static void listCases(List<Case> c) {
        String g = "lists";
        c.add(send(g, "list-push-order-and-length", cmd("RPUSH", "q1", "a", "b", "c"), cmd("LPUSH", "q1", "x", "y"),
                cmd("rpush", "q1", "d"), cmd("LRANGE", "q1", "0", "-1"), cmd("LLEN", "q1"), cmd("LLEN", "q1-absent")));
        c.add(send(g, "list-pop-without-count", cmd("RPUSH", "q2", "a", "b", "c"), cmd("LPOP", "q2"), cmd("RPOP", "q2"),
                cmd("LRANGE", "q2", "0", "-1"), cmd("LPOP", "q2-absent"), cmd("RPOP", "q2-absent")));
        c.add(send(g, "list-pop-with-count", cmd("RPUSH", "q3", "a", "b", "c", "d", "e", "f"), cmd("LPOP", "q3", "2"),
                cmd("RPOP", "q3", "2"), cmd("LPOP", "q3", "0"), cmd("RPOP", "q3", "1"), cmd("RPOP", "q3", "100"),
                cmd("EXISTS", "q3")));
        c.add(send(g, "list-pop-absent-with-count", cmd("LPOP", "q4", "1"), cmd("RPOP", "q4", "5"), cmd("LPOP", "q4", "0")));
        List<byte[]> counts = new ArrayList<>(List.of(cmd("RPUSH", "q5", "a", "b")));
        for (String count : List.of("-1", "abc", "01", "+1", "-0", "", " 1", "1.0", "9223372036854775808", "-9223372036854775808")) {
            counts.add(cmd("LPOP", "q5", count));
            counts.add(cmd("RPOP", "q5-absent", count));
        }
        counts.add(cmd("LPOP", "q5", "9223372036854775807"));
        c.add(send(g, "list-pop-count-errors", counts.toArray(byte[][]::new)));
        c.add(send(g, "list-emptied-is-gone", cmd("RPUSH", "q6", "a"), cmd("RPOP", "q6"), cmd("EXISTS", "q6"), cmd("LLEN", "q6"),
                cmd("TTL", "q6"), cmd("LRANGE", "q6", "0", "-1"), cmd("SET", "q6", "s", "NX"), cmd("GET", "q6")));
        List<byte[]> ranges = new ArrayList<>(List.of(cmd("RPUSH", "q7", "a", "b", "c", "d", "e")));
        String min = Long.toString(Long.MIN_VALUE);
        String max = Long.toString(Long.MAX_VALUE);
        for (int start = -7; start <= 7; start++) {
            for (int stop = -7; stop <= 7; stop++) {
                ranges.add(cmd("LRANGE", "q7", Integer.toString(start), Integer.toString(stop)));
            }
        }
        for (String[] r : new String[][] {{min, max}, {max, min}, {min, min}, {max, max}, {"0", max}, {min, "-1"}}) {
            ranges.add(cmd("LRANGE", "q7", r[0], r[1]));
        }
        ranges.add(cmd("LRANGE", "q7-absent", "0", "-1"));
        c.add(send(g, "lrange-every-pair-of-indexes", ranges.toArray(byte[][]::new)));
        c.add(send(g, "lrange-not-an-integer", cmd("RPUSH", "q8", "a"), cmd("LRANGE", "q8", "x", "1"), cmd("LRANGE", "q8", "0", "01"),
                cmd("LRANGE", "q8-absent", "0", "+1"), cmd("LRANGE", "q8", "9223372036854775808", "0"), cmd("SET", "q8s", "v"),
                cmd("LRANGE", "q8s", "x", "1"), cmd("LRANGE", "q8", "", "1")));
        c.add(send(g, "list-arity", cmd("LPUSH"), cmd("LPUSH", "q9"), cmd("RPUSH", "q9"), cmd("LPOP"), cmd("LPOP", "q9", "1", "2"),
                cmd("RPOP"), cmd("RPOP", "q9", "1", "2"), cmd("LRANGE", "q9"), cmd("LRANGE", "q9", "0"),
                cmd("LRANGE", "q9", "0", "1", "2"), cmd("LLEN"), cmd("LLEN", "q9", "q9"), cmd("EXISTS", "q9")));
        // Every command against a key of the other type.
        c.add(send(g, "string-commands-on-a-list", cmd("RPUSH", "q10", "a"), cmd("GET", "q10"), cmd("INCR", "q10"), cmd("DECR", "q10"),
                cmd("INCRBY", "q10", "5"), cmd("INCRBY", "q10", "x"), cmd("SET", "q10b", "v"), cmd("MGET", "q10b", "q10", "q10-absent"),
                cmd("SET", "q10", "w", "NX"), cmd("LRANGE", "q10", "0", "-1")));
        c.add(send(g, "list-commands-on-a-string", cmd("SET", "q11", "v"), cmd("LPUSH", "q11", "a"), cmd("RPUSH", "q11", "a"),
                cmd("LPOP", "q11"), cmd("RPOP", "q11"), cmd("LPOP", "q11", "2"), cmd("RPOP", "q11", "0"), cmd("LPOP", "q11", "-1"),
                cmd("LRANGE", "q11", "0", "-1"), cmd("LLEN", "q11"), cmd("GET", "q11")));
        c.add(send(g, "set-and-mset-replace-a-list", cmd("RPUSH", "q12", "a"), cmd("EXPIRE", "q12", "100"), cmd("SET", "q12", "s"),
                cmd("GET", "q12"), cmd("TTL", "q12"), cmd("RPUSH", "q12b", "a"), cmd("SET", "q12b", "x", "XX"), cmd("GET", "q12b"),
                cmd("RPUSH", "q12c", "a"), cmd("MSET", "q12c", "1", "q12d", "2"), cmd("MGET", "q12c", "q12d")));
        c.add(send(g, "del-and-exists-on-lists", cmd("RPUSH", "q13", "a", "b"), cmd("SET", "q13s", "v"),
                cmd("EXISTS", "q13", "q13", "q13s"), cmd("DEL", "q13", "q13s", "q13", "q13-absent"), cmd("EXISTS", "q13"),
                cmd("RPUSH", "q13", "z"), cmd("LRANGE", "q13", "0", "-1")));
        c.add(send(g, "list-ttl-kept-by-pushes-and-pops", cmd("RPUSH", "q14", "a", "b", "c"), cmd("TTL", "q14"),
                cmd("EXPIRE", "q14", "100"), cmd("LPUSH", "q14", "z"), cmd("TTL", "q14"), cmd("RPOP", "q14", "2"), cmd("TTL", "q14"),
                cmd("PERSIST", "q14"), cmd("TTL", "q14"), cmd("PERSIST", "q14"), cmd("EXPIRE", "q14", "0"), cmd("EXISTS", "q14")));
        c.add(send(g, "list-created-again-has-no-ttl", cmd("RPUSH", "q15", "a"), cmd("EXPIRE", "q15", "100"), cmd("LPOP", "q15"),
                cmd("RPUSH", "q15", "b"), cmd("TTL", "q15"), cmd("LRANGE", "q15", "0", "-1")));
        c.add(steps(g, "expired-list-is-absent", new Send(concat(cmd("RPUSH", "q16", "a", "b"), cmd("PEXPIRE", "q16", "1"))),
                new Pause(50), new Send(concat(cmd("LLEN", "q16"), cmd("LPOP", "q16", "1"), cmd("GET", "q16"), cmd("INCR", "q16")))));
        c.add(send(g, "list-binary-empty-and-large-elements", cmd("RPUSH".getBytes(), "q17".getBytes(),
                new byte[] {0, '\r', '\n', (byte) 0xff}, new byte[0], new byte[1 << 20]), cmd("LRANGE", "q17", "0", "-1"),
                cmd("RPOP", "q17"), cmd("LPOP", "q17", "2")));
        List<String> many = new ArrayList<>(List.of("RPUSH", "q18"));
        for (int k = 0; k < 100_000; k++) {
            many.add("element-" + k);
        }
        c.add(send(g, "list-of-100000-elements", cmd(many.toArray(String[]::new)), cmd("LRANGE", "q18", "0", "-1"),
                cmd("LRANGE", "q18", "50000", "50002"), cmd("LPOP", "q18", "99999"), cmd("LLEN", "q18")));
        List<byte[]> reuse = new ArrayList<>(List.of(cmd("RPUSH", "q19", "a", "b", "c")));
        for (int k = 0; k < 50; k++) { // the same places popped and pushed again (ADR-010, L-6)
            reuse.add(cmd("RPOP", "q19"));
            reuse.add(cmd("RPUSH", "q19", "r" + k));
            reuse.add(cmd("LPOP", "q19", "2"));
            reuse.add(cmd("LPUSH", "q19", "l" + k, "m" + k));
            reuse.add(cmd("LRANGE", "q19", "0", "-1"));
        }
        c.add(send(g, "list-popped-and-pushed-again", reuse.toArray(byte[][]::new)));
    }

    /**
     * ADR-010, section 5: every row about hashes and about a hash under another type's command. A case
     * with an {@code HGETALL} of several fields compares pairs; its other replies are compared as they are.
     */
    private static void hashCases(List<Case> c) {
        String g = "hashes";
        c.add(pairs(g, "hset-counts-new-fields", cmd("HSET", "w1", "a", "1", "b", "2"), cmd("HSET", "w1", "a", "9", "c", "3"),
                cmd("hset", "w1", "a", "9"), cmd("HGETALL", "w1"), cmd("HLEN", "w1")));
        c.add(pairs(g, "hset-repeated-field", cmd("HSET", "w2", "d", "1", "d", "2"), cmd("HGET", "w2", "d"),
                cmd("HSET", "w2", "e", "1", "d", "3", "e", "4"), cmd("HGETALL", "w2")));
        c.add(send(g, "hget-present-and-absent", cmd("HSET", "w3", "a", "1"), cmd("HGET", "w3", "a"), cmd("HGET", "w3", "A"),
                cmd("HGET", "w3-absent", "a"), cmd("HLEN", "w3-absent"), cmd("HGETALL", "w3-absent"), cmd("HDEL", "w3-absent", "a")));
        c.add(pairs(g, "hdel-counts-a-field-once", cmd("HSET", "w4", "a", "1", "b", "2", "c", "3"), cmd("HDEL", "w4", "a", "a", "none"),
                cmd("HDEL", "w4", "a"), cmd("HLEN", "w4"), cmd("HGETALL", "w4")));
        c.add(send(g, "hash-emptied-is-gone", cmd("HSET", "w5", "a", "1", "b", "2"), cmd("HDEL", "w5", "b", "a"), cmd("EXISTS", "w5"),
                cmd("HLEN", "w5"), cmd("TTL", "w5"), cmd("HGETALL", "w5"), cmd("SET", "w5", "s", "NX"), cmd("GET", "w5")));
        c.add(send(g, "hash-arity", cmd("HSET"), cmd("HSET", "w6"), cmd("HSET", "w6", "a"), cmd("HSET", "w6", "a", "1", "b"),
                cmd("HGET"), cmd("HGET", "w6"), cmd("HGET", "w6", "a", "b"), cmd("HDEL"), cmd("HDEL", "w6"), cmd("HGETALL"),
                cmd("HGETALL", "w6", "w6"), cmd("HLEN"), cmd("HLEN", "w6", "w6"), cmd("EXISTS", "w6")));
        c.add(send(g, "string-commands-on-a-hash", cmd("HSET", "w7", "a", "1"), cmd("GET", "w7"), cmd("INCR", "w7"), cmd("DECR", "w7"),
                cmd("INCRBY", "w7", "2"), cmd("INCRBY", "w7", "abc"), cmd("MGET", "w7", "w7-absent"), cmd("EXISTS", "w7"),
                cmd("SET", "w7", "x", "NX"), cmd("HGETALL", "w7")));
        c.add(send(g, "list-commands-on-a-hash", cmd("HSET", "w8", "a", "1"), cmd("LPUSH", "w8", "x"), cmd("RPUSH", "w8", "x"),
                cmd("LPOP", "w8"), cmd("RPOP", "w8", "0"), cmd("LPOP", "w8", "-1"), cmd("LRANGE", "w8", "0", "-1"),
                cmd("LRANGE", "w8", "x", "1"), cmd("LLEN", "w8"), cmd("HGETALL", "w8")));
        List<byte[]> wrong = new ArrayList<>(List.of(cmd("SET", "w9s", "v"), cmd("RPUSH", "w9l", "x")));
        for (String key : List.of("w9s", "w9l")) {
            wrong.addAll(List.of(cmd("HSET", key, "a", "1"), cmd("HSET", key, "a"), cmd("HGET", key, "a"), cmd("HDEL", key, "a"),
                    cmd("HGETALL", key), cmd("HLEN", key)));
        }
        wrong.addAll(List.of(cmd("GET", "w9s"), cmd("LRANGE", "w9l", "0", "-1")));
        c.add(send(g, "hash-commands-on-other-types", wrong.toArray(byte[][]::new)));
        c.add(send(g, "set-and-mset-replace-a-hash", cmd("HSET", "w10", "a", "1"), cmd("EXPIRE", "w10", "100"), cmd("SET", "w10", "s"),
                cmd("GET", "w10"), cmd("TTL", "w10"), cmd("HSET", "w10b", "a", "1"), cmd("SET", "w10b", "x", "XX"), cmd("GET", "w10b"),
                cmd("HSET", "w10c", "a", "1"), cmd("MSET", "w10c", "1", "w10d", "2"), cmd("MGET", "w10c", "w10d")));
        c.add(send(g, "hash-ttl-kept-by-hset-and-hdel", cmd("HSET", "w11", "a", "1", "b", "2"), cmd("TTL", "w11"),
                cmd("EXPIRE", "w11", "100"), cmd("HSET", "w11", "c", "3", "a", "9"), cmd("TTL", "w11"), cmd("HDEL", "w11", "b", "c"),
                cmd("TTL", "w11"), cmd("HGETALL", "w11"), cmd("PERSIST", "w11"), cmd("TTL", "w11"), cmd("PERSIST", "w11")));
        c.add(send(g, "hash-created-again-has-no-ttl", cmd("HSET", "w12", "a", "1"), cmd("EXPIRE", "w12", "100"), cmd("HDEL", "w12", "a"),
                cmd("HSET", "w12", "b", "2"), cmd("TTL", "w12"), cmd("HGETALL", "w12"), cmd("DEL", "w12"), cmd("RPUSH", "w12", "x"),
                cmd("TTL", "w12"), cmd("LRANGE", "w12", "0", "-1")));
        c.add(steps(g, "expired-hash-is-absent", new Send(concat(cmd("HSET", "w13", "a", "1"), cmd("PEXPIRE", "w13", "1"))), new Pause(50),
                new Send(concat(cmd("HLEN", "w13"), cmd("HGET", "w13", "a"), cmd("HDEL", "w13", "a"), cmd("GET", "w13"),
                        cmd("HSET", "w13", "b", "2"), cmd("TTL", "w13"), cmd("HGETALL", "w13")))));
        byte[] binary = {0, '\r', '\n', (byte) 0xff};
        c.add(pairs(g, "hash-binary-empty-and-large", cmd("HSET".getBytes(), "w14".getBytes(), binary, binary, new byte[0], new byte[0],
                "big".getBytes(), new byte[1 << 20]), cmd("HGET".getBytes(), "w14".getBytes(), binary), cmd("HGET", "w14", ""),
                cmd("HGETALL", "w14")));
        List<String> many = new ArrayList<>(List.of("HSET", "w15"));
        List<String> half = new ArrayList<>(List.of("HDEL", "w15"));
        for (int i = 0; i < 100_000; i++) {
            many.addAll(List.of("field" + i, "value" + i));
            if (i % 2 == 0) {
                half.add("field" + i);
            }
        }
        c.add(pairs(g, "hash-of-100000-fields", cmd(many.toArray(String[]::new)), cmd("HGETALL", "w15"),
                cmd(half.toArray(String[]::new)), cmd("HLEN", "w15"), cmd("HGETALL", "w15"), cmd("DEL", "w15"), cmd("HLEN", "w15")));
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
        String server = opts.get("--server");
        String classpath = opts.get("--strata-classpath");
        Path knownFile = Path.of(opts.get("--known"));
        Path outDir = Path.of(opts.get("--out"));
        if (redisServer == null || classpath == null || server == null) {
            System.err.println("compat: --redis-server, --strata-classpath and --server (threads or event-loop) are required");
            System.exit(2);
        }
        ServerConfig.Layer layer = Main.layer(server);
        String durability = opts.getOrDefault("--durability", "always");
        Files.createDirectories(outDir);
        Map<String, String> known = readKnown(knownFile);

        int redisPort = freePort();
        int strataPort = freePort();
        Process redis = null;
        Process strata = null;
        Path data = Files.createTempDirectory("strata-compat"); // the log
        int status;
        try {
            redis = new ProcessBuilder(redisServer, "--port", String.valueOf(redisPort), "--bind", "127.0.0.1", "--save", "",
                    "--appendonly", "no", "--daemonize", "no")
                    .redirectErrorStream(true).redirectOutput(outDir.resolve("redis-server.log").toFile()).start();
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            strata = new ProcessBuilder(java, "-cp", classpath, "io.github.garima24112000.strata.server.Main", "--port",
                    String.valueOf(strataPort), "--server", server, "--durability", durability, "--dir", data.toString())
                    .redirectErrorStream(true).redirectOutput(outDir.resolve("strata.log").toFile()).start();
            InetSocketAddress redisAddress = new InetSocketAddress("127.0.0.1", redisPort);
            InetSocketAddress strataAddress = new InetSocketAddress("127.0.0.1", strataPort);
            awaitListening(redisAddress, redis, "redis-server");
            awaitListening(strataAddress, strata, "Strata");
            List<Result> results = new ArrayList<>(runCases(redisAddress, strataAddress));
            results.add(maxClients(redisServer, outDir, layer));
            writeOutcomes(results, outDir.resolve("strata-outcomes.txt"));
            System.out.println("compat: Strata's connection layer: " + server + ", durability: " + durability);
            status = compare(results, known);
        } finally {
            stop(strata);
            stop(redis);
            try (Stream<Path> files = Files.list(data)) {
                for (Path file : files.toList()) {
                    Files.delete(file);
                }
            }
            Files.delete(data);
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
            results.add(new Result(c.group(), c.name(), normalized(c, run(redis, c)), normalized(c, run(strata, c))));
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
