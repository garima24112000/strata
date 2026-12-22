package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.ManualClock;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * The manual test server (ADR-003, section 8): the real server with a commit stage controlled from
 * the terminal. Test code only, never in the production jar. Run:
 * {@code ./gradlew -q --console=plain :server:manualServer}, then connect with
 * {@code redis-cli -p 6380}. Options: {@code --port N} (default 6380), {@code --paused},
 * {@code --server threads|event-loop} (default: the production server's default). The connection
 * layer it runs is printed at start.
 */
public final class ManualServer {
    private ManualServer() {
    }

    public static void main(String[] args) throws Exception {
        int port = ServerConfig.DEFAULT_PORT;
        boolean paused = false;
        ServerConfig config = ServerConfig.defaults();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--paused" -> paused = true;
                case "--server" -> config = config.withConnectionLayer(Main.layer(args[++i]));
                default -> {
                    System.err.println("usage: ManualServer [--port N] [--paused] [--server threads|event-loop]");
                    System.exit(2);
                }
            }
        }
        ControllableCommitStage stage = paused ? ControllableCommitStage.paused() : ControllableCommitStage.running();
        ServerLog log = ServerLog.stderr();
        log.warn("manual test server: the commit stage is controlled from this console and persists nothing");
        ManualClock clock = ManualClock.real(); // follows the wall clock until the console freezes it (ADR-009)
        StrataServer server = StrataServer.start(config.withPort(port), stage,
                StrataServer.executorSettings(log).withClock(clock), log, cause -> System.err.println("fatal: " + cause),
                ReplyObserver.NONE);
        System.out.println("listening on " + server.address() + " (connection layer: " + Main.layerName(config.connectionLayer())
                + "); connect with: redis-cli -p " + server.address().getPort());
        System.out.println(ManualConsole.HELP);
        ManualConsole console = new ManualConsole(stage, server, clock, System.out);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        System.out.print("> ");
        System.out.flush();
        while ((line = in.readLine()) != null && console.handle(line)) {
            System.out.print("> ");
            System.out.flush();
        }
        server.close();
        System.out.println("stopped");
    }
}
