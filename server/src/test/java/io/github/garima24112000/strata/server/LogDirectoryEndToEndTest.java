package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.LogSecrets;
import io.github.garima24112000.strata.engine.MemtableLimits;
import io.github.garima24112000.strata.server.Persistence.Durability;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The production server on a real log directory: {@link Main#start}, a restart, a refused start, the limit, and what it never shows. */
class LogDirectoryEndToEndTest {
    @TempDir
    Path directory;
    private final RecordingLog log = new RecordingLog();
    /** Every byte a client was sent. */
    private final ByteArrayOutputStream shown = new ByteArrayOutputStream();

    private ServerConfig config() {
        return ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer())
                .withPersistence(Persistence.DEFAULT.withDirectory(directory.resolve("new").resolve("data")));
    }

    private Path data() {
        return config().persistence().directory();
    }

    private Path lastFile() throws IOException {
        try (Stream<Path> files = Files.list(data())) {
            return files.filter(f -> f.toString().endsWith(".log")).max(Path::compareTo).orElseThrow();
        }
    }

    /** Runs the commands on a server of their own, and returns the replies. */
    private List<String> serve(ServerConfig config, String[]... commands) throws IOException {
        StrataServer server = Main.start(config, log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            c.send(commands);
            List<String> replies = c.readTexts(commands.length);
            replies.forEach(r -> shown.writeBytes(r.getBytes(StandardCharsets.ISO_8859_1)));
            return replies;
        } finally {
            server.close();
        }
    }

    private static String[] args(String line) {
        return line.split(" ");
    }

    @Test
    void whatWasWrittenIsThereAfterARestartAndTheLogSaysWhatItFound() throws Exception {
        serve(config(), args("SET s v EX 1000"), args("RPUSH l x y"), args("HSET h f 1"), args("MSET a 1 b 2"));
        assertTrue(log.contains("INFO log in ") && log.contains(": new and empty"), log.lines().toString());
        assertTrue(log.contains("durability: always"), log.lines().toString());
        List<String> replies = serve(config(), args("GET s"), args("LRANGE l 0 -1"), args("HGET h f"), args("MGET a b"), args("DBSIZE"));
        assertEquals(List.of("$1\r\nv\r\n", "*2\r\n$1\r\nx\r\n$1\r\ny\r\n", "$1\r\n1\r\n", "*2\r\n$1\r\n1\r\n$1\r\n2\r\n", ":5\r\n"), replies);
        assertTrue(log.contains("4 records recovered, through seq 4"), log.lines().toString());
        assertFalse(log.contains("WARN"), log.lines().toString());
    }

    @Test
    void anInterruptedWriteIsCutWithAWarning() throws Exception {
        serve(config(), args("SET k v"));
        Files.write(lastFile(), "garbage".getBytes(StandardCharsets.US_ASCII), StandardOpenOption.APPEND);
        assertEquals(List.of("$1\r\nv\r\n"), serve(config(), args("GET k")));
        assertTrue(log.contains("WARN cut 7 bytes after the last good record") && log.contains("from seq 2 on"), log.lines().toString());
    }

    /** ADR-004, section 9. */
    @Test
    void atTheLogsLimitTheServerIsReadOnlyAlsoAfterARestart() throws Exception {
        ServerConfig small = config();
        small = small.withPersistence(small.persistence().withMaxDiskBytes(300));
        String readOnly = "-READONLY persistence failed at seq 3; no writes are accepted until restart\r\n";
        String uncertain = "-UNCERTAIN persistence failed at seq 3; the outcome of this write is unknown\r\n";
        String value = "v".repeat(40);
        StrataServer server = Main.start(small, log, cause -> { });
        try (RespClient c = new RespClient(server.address())) {
            for (String expected : List.of("+OK\r\n", "+OK\r\n", uncertain, readOnly)) {
                c.send("SET", "k", value);
                assertEquals(expected, c.readText());
            }
        } finally {
            server.close();
        }
        assertTrue(log.contains("half of its limit") && log.contains("above the limit of 300 (--max-disk-bytes)"), log.lines().toString());
        assertEquals(List.of("$40\r\n" + value + "\r\n", uncertain), serve(small, args("GET k"), args("SET k " + value)));
        assertEquals(List.of("+OK\r\n"), serve(config(), args("SET k " + value)), "a higher limit lets it go on");
    }

    /** ADR-011, section 12: tables are written at both levels with the server's own limits, and never without a log. */
    @Test
    void theServerHasMemtablesUnlessNothingIsSaved() throws Exception {
        assertEquals(new MemtableLimits(64L << 20, 256L << 20, 2, 2), MemtableLimits.DEFAULT);
        for (Durability level : Durability.values()) {
            ServerConfig config = config().withPersistence(new Persistence(level, directory.resolve("data-" + level),
                    Persistence.DEFAULT.maxDiskBytes(), Persistence.DEFAULT.segmentBytes()));
            serve(config, args("SET k v"));
            String info = serve(config, args("INFO persistence")).getLast(); // after a start, so the write is committed
            assertEquals(level != Durability.NONE, info.contains("\r\nmemtable_bytes:"), info);
            assertFalse(info.contains("\r\nmemtable_bytes:0\r\n"), "the write is in a memtable: " + info);
        }
    }

    @Test
    void aStartThatFailsGivesTheDirectoryBack() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, config().bind())) {
            assertThrows(IOException.class, () -> Main.start(config().withPort(taken.getLocalPort()), log, cause -> { }));
        }
        StrataServer server = Main.start(config(), log, cause -> { });
        try {
            IOException inUse = assertThrows(IOException.class, () -> Main.start(config(), log, cause -> { }));
            assertTrue(inUse.getMessage().contains("in use"), inUse.getMessage());
        } finally {
            server.close();
        }
        serve(config(), args("PING"));
    }

    /**
     * ADR-004, section 1: whoever knows them could forge a record. Everything a client can be sent and everything the server
     * logs, also about damage, contains neither the log id nor the secret, in any form.
     */
    @Test
    void theLogIdAndTheSecretAreNeverShown() throws Exception {
        String[][] everything = {args("INFO"), args("INFO persistence"), args("INFO server"), args("INFO all"), args("SET k v"), args("GET k"),
                args("LPUSH k x"), args("MSET a 1 b 2"), args("RPUSH l x"), args("LRANGE l 0 -1"), args("HSET h f v"), args("HGETALL h"),
                args("DBSIZE"), args("CONFIG GET *"), args("DEBUG LOG"), args("KEYS *"), args("DUMP k"), args("ECHO x"), args("GET"),
                args("SET k v EX 0"), args("INCR k"), args("TTL k"), args("PING")};
        serve(config(), everything);
        Path file = lastFile();
        byte[] header = Arrays.copyOf(Files.readAllBytes(file), 64);
        assertFalse(LogSecrets.shownIn(header, data()).isEmpty(), "the check finds them where they are");

        Files.write(file, new byte[] {1, 2, 3}, StandardOpenOption.APPEND);
        serve(config(), everything); // logs a cut
        byte[] good = Files.readAllBytes(lastFile());
        // Damage in every part of the header, and in the first record.
        for (int at : new int[] {0, 9, 17, 25, 33, 41, 49, 57, 61, 70, 100}) {
            byte[] damaged = good.clone();
            damaged[at] ^= 0x55;
            Files.write(lastFile(), damaged);
            IOException refused = assertThrows(IOException.class, () -> Main.start(config(), log, cause -> { }), "damage at " + at);
            log.error("the message of the refused start", refused);
        }
        Files.write(lastFile(), good);
        serve(config(), everything);
        assertTrue(shown.size() > 3_000 && log.lines().size() > 20, shown.size() + " bytes, " + log.lines().size() + " lines");
        assertEquals(List.of(), LogSecrets.shownIn(shown.toByteArray(), data()));
        assertEquals(List.of(), LogSecrets.shownIn(String.join("\n", log.lines()).getBytes(StandardCharsets.UTF_8), data()));
    }
}
