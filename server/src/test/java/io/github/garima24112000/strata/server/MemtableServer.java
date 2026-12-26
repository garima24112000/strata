package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.DurableLog;
import io.github.garima24112000.strata.engine.ExecutorSettings;
import io.github.garima24112000.strata.engine.LogLevel;
import io.github.garima24112000.strata.engine.MemtableLimits;
import java.nio.file.Path;

/**
 * The production server with or without memtables, for {@code scripts/bench-memtable.sh}: {@code on|off PORT DIRECTORY}, at
 * {@code everysec} on the event loop. Nothing frees a frozen memtable yet, so it is for short runs only. Test code; not a test.
 */
public final class MemtableServer {
    private MemtableServer() {
    }

    public static void main(String[] args) throws Exception {
        ServerLog log = ServerLog.stderr();
        DurableLog recovered = DurableLog.open(Path.of(args[2]), LogLevel.EVERYSEC, Persistence.DEFAULT.maxLogBytes(),
                Persistence.DEFAULT.segmentBytes(), log::info, log::warn);
        ExecutorSettings settings = StrataServer.executorSettings(log).withMemtables(args[0].equals("on") ? MemtableLimits.DEFAULT : null);
        StrataServer server = StrataServer.start(ServerConfig.defaults().withPort(Integer.parseInt(args[1])), recovered.stage(),
                recovered.state(), settings, log, cause -> Runtime.getRuntime().halt(1), ReplyObserver.NONE);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(server::close));
        server.terminated().join();
    }
}
