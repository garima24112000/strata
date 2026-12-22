package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ImmediateCommitStage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * The production server: {@code ./gradlew :server:run}, or
 * {@code --args='--port 6380 --bind 127.0.0.1 --server threads'}. The event loop is the default
 * connection layer (ADR-001, section 6); {@code --server threads} runs the virtual-thread server.
 * Listens on 127.0.0.1:6380 by default (ADR-002, section 7), so it does not clash with a local Redis.
 */
public final class Main {
    static final String USAGE = "usage: strata [--port N] [--bind ADDRESS] [--server threads|event-loop]   "
            + "(defaults: --port 6380 --bind 127.0.0.1 --server event-loop)";
    static final String NOT_PERSISTED = "Strata persists nothing yet: every write is lost when the server stops "
            + "(its commit stage commits in memory only until the write-ahead log exists)";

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
        StrataServer server = start(config, log, cause -> System.exit(1));
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("strata-shutdown").unstarted(server::close));
        server.terminated().join();
    }

    /** Starts the production server: the commit stage that commits at once, and the warnings. */
    static StrataServer start(ServerConfig config, ServerLog log, Consumer<Throwable> onFatal) throws IOException {
        log.warn(NOT_PERSISTED);
        StrataServer server = StrataServer.start(config, new ImmediateCommitStage(), log, onFatal);
        log.info("Strata listening on " + server.address() + " (RESP2: "
                + Arrays.stream(CommandCodec.Name.values()).map(Enum::name).collect(Collectors.joining(" ")) + "; connection layer: "
                + layerName(config.connectionLayer()) + ")");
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
                default -> throw new IllegalArgumentException("unknown option: " + a);
            }
        }
        return config;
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
