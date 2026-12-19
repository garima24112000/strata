package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The manual server's console (ADR-003, section 8): one command per line controls the commit stage.
 * An unknown or malformed command prints a message and changes nothing; it never stops the server.
 */
final class ManualConsole {
    static final String HELP = String.join("\n",
            "commands (one per line):",
            "  status            stage mode, commit point, last assigned seq, failure point, pending seqs,",
            "                    overlay keys with their seqs, held replies per connection, credits",
            "  pause             hold every write that is not yet committed",
            "  resume            commit everything held, then each write as it arrives",
            "  release [SEQ]     commit through SEQ (all held writes if no SEQ)",
            "  delay MS          wait MS milliseconds before each commit (running mode)",
            "  fail [SEQ]        fail from SEQ when commits reach it (now, from the first uncommitted seq, if no SEQ)",
            "  help              this text",
            "  quit              shut the server down and exit");

    private final ControllableCommitStage stage;
    private final StrataServer server;
    private final PrintStream out;

    ManualConsole(ControllableCommitStage stage, StrataServer server, PrintStream out) {
        this.stage = stage;
        this.server = server;
        this.out = out;
    }

    /** Runs one line; false after {@code quit}. */
    boolean handle(String line) {
        String[] words = line.trim().split("\\s+");
        String command = words[0].toLowerCase(Locale.ROOT);
        try {
            switch (command) {
                case "" -> { }
                case "status" -> out.println(status());
                case "pause" -> {
                    stage.pause();
                    out.println("paused: " + stage.status());
                }
                case "resume" -> {
                    stage.resume();
                    out.println("resumed: " + stage.status());
                }
                case "release" -> {
                    if (words.length > 1) {
                        stage.releaseThrough(Long.parseLong(words[1]));
                    } else {
                        stage.releaseAll();
                    }
                    out.println("released: " + stage.status());
                }
                case "delay" -> {
                    if (words.length < 2) {
                        out.println("delay needs a number of milliseconds, for example: delay 500");
                        return true;
                    }
                    stage.delay(Duration.ofMillis(Long.parseLong(words[1])));
                    out.println("delay set: " + stage.status());
                }
                case "fail" -> {
                    if (words.length > 1) {
                        stage.failAt(Long.parseLong(words[1]));
                    } else {
                        stage.failNow();
                    }
                    out.println("fail: " + stage.status());
                }
                case "help" -> out.println(HELP);
                case "quit", "exit" -> {
                    out.println("shutting down");
                    return false;
                }
                default -> out.println("unknown command '" + words[0] + "'; type help");
            }
        } catch (NumberFormatException e) {
            out.println("not a number: " + e.getMessage() + "; type help");
        } catch (IllegalArgumentException | IllegalStateException e) {
            out.println("refused: " + e.getMessage());
        }
        return true;
    }

    /** At most this many seqs, keys or connections are listed in a status line; the rest are counted. */
    static final int LISTED = 20;

    private String status() {
        String engine;
        try {
            List<Connection> connections = server.connections().stream().sorted(java.util.Comparator.comparingLong(c -> c.id)).toList();
            engine = server.view(v -> {
                StringBuilder b = new StringBuilder();
                b.append("commit point C=").append(v.commitPoint()).append(", last assigned L=").append(v.lastAssigned());
                if (v.failurePoint() != 0) {
                    b.append(", failed from F=").append(v.failurePoint()).append(" (read-only)");
                }
                b.append("\npending seqs: ").append(listed(v.pendingSeqs().stream().map(String::valueOf).toList()));
                b.append("\noverlay: ").append(listed(v.overlay().entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .map(e -> e.getKey() + " -> seq " + e.getValue().seq()
                                + (e.getValue().value() == null ? " (delete)" : " (" + e.getValue().value().length + " bytes)"))
                        .toList()));
                List<String> held = new ArrayList<>();
                for (Connection c : connections) {
                    int n = v.heldReplies(c.session);
                    if (n > 0) {
                        held.add("connection " + c.id + ": " + n);
                    }
                }
                b.append("\nheld replies: ").append(listed(held));
                return b.toString();
            }, Duration.ofSeconds(5));
        } catch (IllegalStateException e) {
            engine = "engine not answering: " + e.getMessage();
        }
        return "stage: " + stage.status() + "\nengine: " + engine + "\ncredits: " + server.creditSnapshot();
    }

    private static String listed(List<String> items) {
        if (items.isEmpty()) {
            return "none";
        }
        String shown = String.join(", ", items.subList(0, Math.min(items.size(), LISTED)));
        return items.size() > LISTED ? shown + ", ... and " + (items.size() - LISTED) + " more" : shown;
    }
}
