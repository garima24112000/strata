package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.LogOnTestDisk;
import io.github.garima24112000.strata.protocol.BulkString;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-010, section 7: {@code INFO} says only what Strata has, shows committed state, and never waits; {@code DBSIZE} over sockets. */
class InfoTest {
    private static final Map<String, List<String>> FIELDS = new LinkedHashMap<>();

    static {
        FIELDS.put("Server", List.of("server_name", "strata_version", "java_version", "os", "arch_bits", "process_id", "tcp_port",
                "uptime_in_seconds", "connection_layer"));
        FIELDS.put("Clients", List.of("connected_clients", "maxclients"));
        FIELDS.put("Memory", List.of("jvm_heap_used_bytes", "jvm_heap_max_bytes"));
        FIELDS.put("Persistence", List.of("persistence", "durability", "last_assigned_seq", "commit_point", "pending_writes",
                "read_only", "failed_from_seq"));
        FIELDS.put("Stats", List.of("total_connections_received", "total_commands_processed", "expired_keys"));
        FIELDS.put("Keyspace", List.of("db0"));
    }

    private static String info(RespClient c, String... sections) throws IOException {
        List<String> args = new ArrayList<>(List.of("INFO"));
        args.addAll(List.of(sections));
        c.send(args.toArray(String[]::new));
        return new String(((BulkString) c.read()).toByteArray(), StandardCharsets.UTF_8);
    }

    /** Section to its field names, in the order sent; fails on a line that is neither, or without CRLF. */
    private static Map<String, List<String>> layout(String info) {
        Map<String, List<String>> sections = new LinkedHashMap<>();
        String section = null;
        assertTrue(info.isEmpty() || info.endsWith("\r\n"), info);
        for (String line : info.split("\r\n")) {
            if (line.startsWith("# ")) {
                section = line.substring(2);
                sections.put(section, new ArrayList<>());
            } else if (!line.isEmpty()) {
                assertTrue(line.matches("[a-z0-9_]+:[^\r\n]+"), "not a field: " + line);
                sections.get(section).add(line.substring(0, line.indexOf(':')));
            }
        }
        return sections;
    }

    private static Map<String, String> fields(String info) {
        Map<String, String> fields = new LinkedHashMap<>();
        info.lines().filter(l -> l.contains(":")).forEach(l -> fields.put(l.substring(0, l.indexOf(':')), l.substring(l.indexOf(':') + 1)));
        return fields;
    }

    /** The whole list: a field added later must be added here and in ADR-010, with what makes it true. */
    @Test
    void hasExactlyTheDocumentedFieldsAndTheirValuesAreTrue() throws Exception {
        try (TestServer t = new TestServer(); RespClient c = t.client()) {
            c.send("SET", "k", "v", "EX", "100");
            assertEquals("+OK\r\n", c.readText());
            t.view(v -> v.commitPoint()); // the commit is applied before the reply, so before this
            String info = info(c);
            assertEquals(FIELDS, layout(info));
            assertFalse(info.contains("redis"), "nothing in INFO may claim to be Redis: " + info);
            Map<String, String> f = fields(info);
            assertEquals("strata", f.get("server_name"));
            assertTrue(f.get("strata_version").matches("[0-9]+\\.[0-9]+\\.[0-9]+(-dev)?"), f.get("strata_version"));
            assertEquals(System.getProperty("java.version"), f.get("java_version"));
            assertEquals(Long.toString(ProcessHandle.current().pid()), f.get("process_id"));
            assertEquals(Integer.toString(t.server.address().getPort()), f.get("tcp_port"));
            assertEquals(Main.layerName(TestServer.taskLayer()), f.get("connection_layer"));
            assertTrue(Long.parseLong(f.get("uptime_in_seconds")) >= 0);
            assertEquals("1", f.get("connected_clients"));
            assertEquals("10000", f.get("maxclients"));
            long used = Long.parseLong(f.get("jvm_heap_used_bytes"));
            long max = Long.parseLong(f.get("jvm_heap_max_bytes"));
            assertTrue(used > 0 && used <= max, used + " of " + max);
            assertEquals(Runtime.getRuntime().maxMemory(), max);
            assertEquals(List.of("none", "none", "1", "1", "0", "0", "0"), FIELDS.get("Persistence").stream().map(f::get).toList());
            assertEquals("keys=1,expires=1", f.get("db0"));
        }
    }

    /** Planted T17. Answers at once while commits are stopped, and a pending write shows only as pending. */
    @Test
    void showsCommittedStateOnly() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running());
                RespClient writer = t.client(); RespClient reader = t.client()) {
            writer.send("MSET", "a", "1", "b", "2");
            assertEquals("+OK\r\n", writer.readText());
            t.stage.pause();
            writer.send(new String[] {"SET", "c", "1", "EX", "100"}, new String[] {"DEL", "a", "b"}, new String[] {"INFO", "keyspace"});
            TestServer.await("both writes and the INFO executed", () -> t.executed() == 4);
            Map<String, String> f = fields(info(reader));
            assertEquals("keys=2,expires=0", f.get("db0"), "INFO shows committed state only");
            assertEquals(List.of("none", "none", "3", "1", "2", "0", "0"), FIELDS.get("Persistence").stream().map(f::get).toList());
            reader.send("DBSIZE");
            TestServer.await("DBSIZE executed", () -> t.executed() == 6);
            assertEquals(0, reader.available(), "DBSIZE counts pending keys, so it waits");
            assertEquals(0, writer.available(), "the writer's INFO keeps its place behind its writes");
            t.stage.resume();
            assertEquals(":1\r\n", reader.readText());
            assertEquals(List.of("+OK\r\n", ":2\r\n", "$34\r\n# Keyspace\r\ndb0:keys=2,expires=0\r\n\r\n"), writer.readTexts(3),
                    "it was computed when it executed, before the two writes committed");
            assertEquals("keys=1,expires=1", fields(info(reader)).get("db0"));
        }
    }

    @Test
    void afterAFailureItSaysReadOnlyAndFromWhichSeq() throws Exception {
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.running()); RespClient c = t.client()) {
            c.send("SET", "a", "1");
            assertEquals("+OK\r\n", c.readText());
            t.stage.pause();
            c.send("SET", "b", "1");
            assertTrue(t.stage.awaitSubmitted(2, TestServer.LIMIT));
            t.stage.failNow();
            assertTrue(c.readText().startsWith("-UNCERTAIN"));
            Map<String, String> f = fields(info(c));
            assertEquals(List.of("none", "none", "2", "1", "0", "1", "2"), FIELDS.get("Persistence").stream().map(f::get).toList());
            assertEquals("keys=1,expires=0", f.get("db0"));
            c.send("DBSIZE");
            assertEquals(":1\r\n", c.readText());
        }
    }

    /** ADR-004, section 6: a server with a log shows more, and only such a server. */
    @Test
    void aServerWithALogShowsItsFields() throws Exception {
        for (LogLevel level : LogLevel.values()) {
            LogOnTestDisk log = LogOnTestDisk.createWithOneFile(level);
            RecordingLog lines = new RecordingLog();
            StrataServer server = StrataServer.start(ServerConfig.defaults().withPort(0).withConnectionLayer(TestServer.taskLayer()),
                    log.log.stage(), log.log.state(), StrataServer.executorSettings(lines), lines, cause -> { }, ReplyObserver.NONE);
            try (RespClient c = new RespClient(server.address())) {
                c.send("SET", "k", "v");
                assertEquals("+OK\r\n", c.readText());
                log.advance(Duration.ofMillis(700));
                Map<String, String> expected = new LinkedHashMap<>();
                boolean always = level == LogLevel.ALWAYS;
                String record = Integer.toString(45 + 1 + 4 + 1 + 8 + 4 + 1);
                expected.put("persistence", "wal");
                expected.put("durability", always ? "always" : "everysec");
                expected.put("last_assigned_seq", "1");
                expected.put("commit_point", "1");
                expected.put("pending_writes", "0");
                expected.put("read_only", "0");
                expected.put("failed_from_seq", "0");
                expected.put("durable_seq", always ? "1" : "0");
                expected.put("unsynced_bytes", always ? "0" : record);
                expected.put("max_unsynced_bytes", always ? "0" : record);
                expected.put("oldest_unsynced_ms", always ? "0" : "700");
                expected.put("max_oldest_unsynced_ms", always ? "0" : "700");
                expected.put("log_stalled", "0");
                expected.put("log_bytes", Integer.toString(72 + 64));
                expected.put("log_segments", "1");
                for (String field : List.of("checkpoint_seq", "tables", "table_bytes", "memtable_bytes", "frozen_memtables", "flush_stalled")) {
                    expected.put(field, "0"); // this one has no memtables
                }
                Map<String, String> shown = fields(info(c, "persistence"));
                assertEquals(List.copyOf(expected.entrySet()), List.copyOf(shown.entrySet()));
            } finally {
                server.close();
            }
        }
    }

    @Test
    void sectionsAreChosenAsInRedis() throws Exception {
        try (TestServer t = new TestServer(); RespClient c = t.client()) {
            assertEquals("# Keyspace\r\n", info(c, "keyspace"), "an empty database has no line");
            assertEquals(List.of("Clients", "Stats"), List.copyOf(layout(info(c, "STATS", "nosuchsection", "clients", "stats")).keySet()));
            assertEquals("", info(c, "nosuchsection"));
            assertEquals("", info(c, ""));
            assertEquals("", info(c, "replication"), "a section Strata does not have is unknown, not filled in");
            for (String all : List.of("default", "all", "Everything")) {
                assertEquals(List.copyOf(FIELDS.keySet()), List.copyOf(layout(info(c, all)).keySet()));
            }
        }
    }

    /** Refused requests are not commands processed, and INFO does not count itself, both as in Redis. */
    @Test
    void theCountersCountWhatTheySay() throws Exception {
        try (TestServer t = new TestServer(); RespClient c = t.client()) {
            t.clock.freeze();
            c.send(new String[] {"SET", "k", "v", "PX", "5"}, new String[] {"NOSUCH"}, new String[] {"GET"}, new String[] {"PING"});
            c.readTexts(4);
            t.clock.advance(6);
            c.send("GET", "k");
            assertEquals("$-1\r\n", c.readText());
            Map<String, String> f = fields(info(c, "stats"));
            assertEquals(Map.of("total_connections_received", "1", "total_commands_processed", "3", "expired_keys", "1"), f);
            try (RespClient second = t.client()) {
                assertEquals("2", fields(info(second, "clients")).get("connected_clients"));
            }
            TestServer.await("the second connection closed", () -> t.openConnections() == 1);
            f = fields(info(c));
            assertEquals(List.of("1", "2", "5"),
                    List.of(f.get("connected_clients"), f.get("total_connections_received"), f.get("total_commands_processed")));
        }
    }
}
