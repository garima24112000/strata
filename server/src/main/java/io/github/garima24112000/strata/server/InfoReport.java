package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.EngineInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * {@code INFO}'s text (ADR-010, section 7), in Redis's layout: {@code # Section}, then {@code field:value}
 * lines, a blank line between sections. It shows only what Strata has and knows: there is no
 * {@code redis_version}, because Strata is not Redis, and no field for a thing that does not exist yet.
 *
 * <p>Rendered on the executor thread: it reads counters and system properties and never waits.
 */
final class InfoReport {
    /** Redis's names for "every section"; Strata's default is every section it has. */
    private static final Set<String> EVERYTHING = Set.of("default", "all", "everything");

    static final String VERSION = version();

    /** What the server knows; read again for each {@code INFO}. */
    record ServerFacts(ServerConfig config, int port, boolean persists, long uptimeSeconds, int connectedClients,
            long connectionsReceived) {
    }

    private InfoReport() {
    }

    static byte[] render(Set<String> sections, ServerFacts server, EngineInfo engine) {
        boolean all = sections.isEmpty() || EVERYTHING.stream().anyMatch(sections::contains);
        StringBuilder out = new StringBuilder();
        if (all || sections.contains("server")) {
            section(out, "Server");
            field(out, "server_name", "strata");
            field(out, "strata_version", VERSION);
            field(out, "java_version", System.getProperty("java.version"));
            field(out, "os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                    + System.getProperty("os.arch"));
            field(out, "arch_bits", System.getProperty("sun.arch.data.model", "unknown"));
            field(out, "process_id", ProcessHandle.current().pid());
            field(out, "tcp_port", server.port());
            field(out, "uptime_in_seconds", server.uptimeSeconds());
            field(out, "connection_layer", Main.layerName(server.config().connectionLayer()));
        }
        if (all || sections.contains("clients")) {
            section(out, "Clients");
            field(out, "connected_clients", server.connectedClients());
            field(out, "maxclients", server.config().maxConnections());
        }
        if (all || sections.contains("memory")) {
            Runtime jvm = Runtime.getRuntime();
            section(out, "Memory");
            // Garbage not yet collected included: not the size of the data, and not Redis's used_memory.
            field(out, "jvm_heap_used_bytes", jvm.totalMemory() - jvm.freeMemory());
            field(out, "jvm_heap_max_bytes", jvm.maxMemory());
        }
        if (all || sections.contains("persistence")) {
            section(out, "Persistence");
            field(out, "persistence", server.persists() ? "wal" : "none");
            field(out, "last_assigned_seq", engine.lastAssigned());
            field(out, "commit_point", engine.commitPoint());
            field(out, "pending_writes", engine.pendingWrites());
            field(out, "read_only", engine.failurePoint() == 0 ? 0 : 1);
            field(out, "failed_from_seq", engine.failurePoint()); // 0: no write has failed
        }
        if (all || sections.contains("stats")) {
            section(out, "Stats");
            field(out, "total_connections_received", server.connectionsReceived());
            field(out, "total_commands_processed", engine.commandsProcessed());
            field(out, "expired_keys", engine.expiredKeys());
        }
        if (all || sections.contains("keyspace")) {
            section(out, "Keyspace");
            if (engine.keys() > 0) { // as in Redis, an empty database has no line
                field(out, "db0", "keys=" + engine.keys() + ",expires=" + engine.expires());
            }
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void section(StringBuilder out, String name) {
        out.append(out.isEmpty() ? "" : "\r\n").append("# ").append(name).append("\r\n");
    }

    private static void field(StringBuilder out, String name, Object value) {
        out.append(name).append(':').append(value).append("\r\n");
    }

    /** The version in strata-version.txt; "-dev": no release has been made. */
    private static String version() {
        try (InputStream in = InfoReport.class.getResourceAsStream("/strata-version.txt")) {
            return in == null ? "unknown" : new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
