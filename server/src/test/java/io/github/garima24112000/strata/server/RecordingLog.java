package io.github.garima24112000.strata.server;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Keeps every log line, for tests that check what was logged. Also echoes to standard error. */
final class RecordingLog implements ServerLog {
    private final ConcurrentLinkedQueue<String> lines = new ConcurrentLinkedQueue<>();
    private final ServerLog echo = ServerLog.stderr();

    @Override
    public void info(String message) {
        lines.add("INFO " + message);
        echo.info(message);
    }

    @Override
    public void warn(String message) {
        lines.add("WARN " + message);
        echo.warn(message);
    }

    @Override
    public void error(String message, Throwable cause) {
        lines.add("ERROR " + message + ": " + cause);
        echo.error(message, cause);
    }

    List<String> lines() {
        return List.copyOf(lines);
    }

    boolean contains(String fragment) {
        return lines.stream().anyMatch(l -> l.contains(fragment));
    }
}
