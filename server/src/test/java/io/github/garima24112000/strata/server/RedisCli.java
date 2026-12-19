package io.github.garima24112000.strata.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs the real {@code redis-cli} against a test server. A missing {@code redis-cli} fails the
 * test; it is never skipped. Found through {@code STRATA_REDIS_CLI}, then {@code PATH}, then the
 * usual Homebrew locations.
 */
final class RedisCli {
    private RedisCli() {
    }

    /** What a finished run printed. */
    record Run(int exit, byte[] out, String err) {
        String text() {
            return new String(out, StandardCharsets.ISO_8859_1);
        }
    }

    static Path binary() {
        return find(System.getenv("STRATA_REDIS_CLI"), System.getenv("PATH"),
                List.of(Path.of("/opt/homebrew/bin/redis-cli"), Path.of("/usr/local/bin/redis-cli")));
    }

    /** The first executable candidate; an AssertionError (a test failure, not a skip) if none. */
    static Path find(String explicit, String path, List<Path> fallbacks) {
        List<Path> candidates = new ArrayList<>();
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(Path.of(explicit));
        }
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (!dir.isEmpty()) {
                    candidates.add(Path.of(dir, "redis-cli"));
                }
            }
        }
        candidates.addAll(fallbacks);
        for (Path p : candidates) {
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        throw new AssertionError("redis-cli not found (looked in STRATA_REDIS_CLI, PATH, " + fallbacks
                + "); these tests need it: install Redis's command-line tools");
    }

    static List<String> command(TestServer t, String... args) {
        List<String> all = new ArrayList<>(List.of(binary().toString(), "-h", t.server.address().getHostString(), "-p",
                String.valueOf(t.server.address().getPort())));
        all.addAll(List.of(args));
        return all;
    }

    /** Starts redis-cli with {@code args}, writes {@code stdin} and closes it. */
    static Process start(TestServer t, byte[] stdin, String... args) throws IOException {
        return start(command(t, args), stdin);
    }

    static Process start(List<String> command, byte[] stdin) throws IOException {
        Process p = new ProcessBuilder(command).start();
        try (OutputStream in = p.getOutputStream()) {
            in.write(stdin);
        }
        return p;
    }

    static Run run(TestServer t, String... args) throws Exception {
        return finish(start(t, new byte[0], args));
    }

    static Run run(TestServer t, byte[] stdin, String... args) throws Exception {
        return finish(start(t, stdin, args));
    }

    /** {@code sh -c script} with {@code $CLI} set to the redis-cli command for this server. */
    static Run shell(TestServer t, String script) throws Exception {
        ProcessBuilder b = new ProcessBuilder("/bin/sh", "-c", script);
        b.environment().put("CLI", String.join(" ", command(t)));
        Process p = b.start();
        p.getOutputStream().close();
        return finish(p);
    }

    /** Waits (at most 10 s) and collects the output. */
    static Run finish(Process p) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread o = Thread.ofVirtual().start(() -> copy(p.getInputStream(), out));
        Thread e = Thread.ofVirtual().start(() -> copy(p.getErrorStream(), err));
        if (!p.waitFor(TestServer.LIMIT.toSeconds(), TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("redis-cli did not finish within " + TestServer.LIMIT);
        }
        o.join();
        e.join();
        return new Run(p.exitValue(), out.toByteArray(), err.toString(StandardCharsets.UTF_8));
    }

    private static void copy(InputStream from, ByteArrayOutputStream to) {
        try {
            from.transferTo(to);
        } catch (IOException ignored) {
            // the process ended
        }
    }
}
