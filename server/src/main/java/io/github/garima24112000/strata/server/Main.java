package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.CommitStage;
import io.github.garima24112000.strata.engine.DurableLog;
import io.github.garima24112000.strata.engine.ImmediateCommitStage;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.MemtableLimits;
import io.github.garima24112000.strata.engine.StartState;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * The production server: {@code ./gradlew :server:run}, or
 * {@code --args='--port 6380 --bind 127.0.0.1 --server threads'}. The event loop is the default
 * connection layer (ADR-001, section 6); {@code --server threads} runs the virtual-thread server.
 * Listens on 127.0.0.1:6380 by default (ADR-002, section 7), so it does not clash with a local Redis.
 * Writes are kept in a log in {@code strata-data} unless {@code --dir} names another directory (ADR-004); it is recovered
 * before the server listens.
 */
public final class Main {
    static final String USAGE = "usage: strata [--port N] [--bind ADDRESS] [--server threads|event-loop] [--dir PATH] "
            + "[--durability always|everysec|none] [--max-disk-bytes N]   (defaults: --dir strata-data --durability always "
            + "--max-disk-bytes " + Persistence.DEFAULT.maxDiskBytes()
            + " --port 6380 --bind 127.0.0.1 --server event-loop)";
    static final String NOT_PERSISTED = "NOTHING IS SAVED: the server runs with --durability none, so every write is lost "
            + "when it stops";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        ServerConfig config;
        try {
            config = parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(USAGE);
            System.exit(2);
            return;
        }
        ServerLog log = ServerLog.stderr();
        StrataServer server;
        try {
            server = start(config, log, cause -> System.exit(1));
        } catch (IOException e) {
            // Printed here: the log's thread may not get to it before the exit.
            System.err.println("Strata did not start: " + (e.getMessage() == null ? e : e.getMessage()));
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("strata-shutdown").unstarted(server::close));
        server.terminated().join();
    }

    /**
     * Starts the production server: recovers the log, then listens.
     *
     * @throws IOException if the log cannot be used, or the address
     */
    static StrataServer start(ServerConfig config, ServerLog log, Consumer<Throwable> onFatal) throws IOException {
        return start(config, log, onFatal, ReplyObserver.NONE);
    }

    /** Opens the log of a server; tests put something between it and the disk. */
    interface LogOpener {
        DurableLog open(Persistence persistence, ServerLog log) throws IOException;
    }

    private static DurableLog openLog(Persistence persistence, ServerLog log) throws IOException {
        return DurableLog.open(persistence.directory(), level(persistence.durability()), persistence.maxDiskBytes(),
                persistence.segmentBytes(), MemtableLimits.DEFAULT, log::info, log::warn);
    }

    static StrataServer start(ServerConfig config, ServerLog log, Consumer<Throwable> onFatal, ReplyObserver observer)
            throws IOException {
        return start(config, log, onFatal, observer, Main::openLog);
    }

    static StrataServer start(ServerConfig config, ServerLog log, Consumer<Throwable> onFatal, ReplyObserver observer, LogOpener opener)
            throws IOException {
        Persistence persistence = config.persistence();
        CommitStage stage;
        StartState state;
        if (persistence.durability() == Persistence.Durability.NONE) {
            log.warn(NOT_PERSISTED);
            stage = new ImmediateCommitStage();
            state = StartState.empty();
        } else {
            DurableLog recovered = opener.open(persistence, log);
            stage = recovered.stage();
            state = recovered.state();
        }
        StrataServer server;
        try {
            server = StrataServer.start(config, stage, state, StrataServer.executorSettings(log), log, onFatal, observer);
        } catch (IOException | RuntimeException e) {
            stage.close(); // gives up the directory
            throw e;
        }
        log.info("Strata listening on " + server.address() + " (RESP2: "
                + Arrays.stream(CommandCodec.Name.values()).map(Enum::name).collect(Collectors.joining(" ")) + "; connection layer: "
                + layerName(config.connectionLayer()) + "; durability: "
                + persistence.durability().name().toLowerCase(Locale.ROOT) + ")");
        return server;
    }

    static ServerConfig parse(String[] args) {
        ServerConfig config = ServerConfig.defaults();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value after " + a);
            }
            String value = args[++i];
            switch (a) {
                case "--port" -> {
                    try {
                        config = config.withPort(Integer.parseInt(value));
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("not a port: " + value);
                    }
                }
                case "--bind" -> {
                    try {
                        config = config.withBind(InetAddress.getByName(value));
                    } catch (UnknownHostException e) {
                        throw new IllegalArgumentException("unknown address: " + value);
                    }
                }
                case "--server" -> config = config.withConnectionLayer(layer(value));
                case "--dir" -> {
                    try {
                        config = config.withPersistence(config.persistence().withDirectory(Path.of(value)));
                    } catch (InvalidPathException e) {
                        throw new IllegalArgumentException("not a path: " + value);
                    }
                }
                case "--durability" ->
                        config = config.withPersistence(config.persistence().withDurability(durability(value)));
                case "--max-disk-bytes" -> {
                    try {
                        config = config.withPersistence(config.persistence().withMaxDiskBytes(Long.parseLong(value)));
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("not a number of bytes: " + value);
                    }
                }
                default -> throw new IllegalArgumentException("unknown option: " + a);
            }
        }
        return config;
    }

    private static Persistence.Durability durability(String value) {
        return switch (value) {
            case "always" -> Persistence.Durability.ALWAYS;
            case "everysec" -> Persistence.Durability.EVERYSEC;
            case "none" -> Persistence.Durability.NONE;
            default -> throw new IllegalArgumentException("unknown durability: " + value + " (always, everysec or none)");
        };
    }

    private static LogLevel level(Persistence.Durability durability) {
        return switch (durability) {
            case ALWAYS -> LogLevel.ALWAYS;
            case EVERYSEC -> LogLevel.EVERYSEC;
            case NONE -> throw new IllegalArgumentException("there is no log");
        };
    }

    /** The value of {@code --server}: {@code threads} or {@code event-loop}. */
    static ServerConfig.Layer layer(String value) {
        return switch (value) {
            case "threads" -> ServerConfig.Layer.THREADS;
            case "event-loop" -> ServerConfig.Layer.EVENT_LOOP;
            default -> throw new IllegalArgumentException("unknown server: " + value + " (threads or event-loop)");
        };
    }

    /** The name {@code --server} takes for {@code layer}. */
    static String layerName(ServerConfig.Layer layer) {
        return layer == ServerConfig.Layer.EVENT_LOOP ? "event-loop" : "threads";
    }
}
