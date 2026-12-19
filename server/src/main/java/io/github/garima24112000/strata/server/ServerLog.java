package io.github.garima24112000.strata.server;

import java.io.PrintStream;
import java.time.Instant;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Where the server logs. Connection threads are virtual, and {@link PrintStream} locks with
 * {@code synchronized} (ADR-002, section 5), so the standard implementation hands each line to a
 * queue that one platform thread prints.
 */
public interface ServerLog {
    void info(String message);

    void warn(String message);

    void error(String message, Throwable cause);

    /** Lines go to standard error, printed by a daemon platform thread. */
    static ServerLog stderr() {
        LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        PrintStream out = System.err;
        Thread.ofPlatform().name("strata-log").daemon(true).start(() -> {
            try {
                while (true) {
                    out.println(lines.take());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return new ServerLog() {
            @Override
            public void info(String message) {
                lines.add(Instant.now() + " INFO  " + message);
            }

            @Override
            public void warn(String message) {
                lines.add(Instant.now() + " WARN  " + message);
            }

            @Override
            public void error(String message, Throwable cause) {
                StringBuilder text = new StringBuilder(Instant.now() + " ERROR " + message);
                for (Throwable t = cause; t != null; t = t.getCause()) {
                    text.append("\n    caused by: ").append(t);
                    for (StackTraceElement e : t.getStackTrace()) {
                        text.append("\n        at ").append(e);
                    }
                }
                lines.add(text.toString());
            }
        };
    }
}
