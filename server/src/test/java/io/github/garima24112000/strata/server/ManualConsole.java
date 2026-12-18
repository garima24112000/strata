package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Locale;

/**
 * The manual server's console (ADR-003, section 8): one command per line controls the commit stage.
 * An unknown or malformed command prints a message and changes nothing; it never stops the server.
 */
final class ManualConsole {
    static final String HELP = String.join("\n",
            "commands (one per line):",
            "  status            stage mode, submitted and committed seqs, commit point, credits",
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

    private String status() {
        String engine;
        try {
            engine = server.view(v -> "commit point C=" + v.commitPoint() + ", last assigned L=" + v.lastAssigned()
                    + (v.failurePoint() != 0 ? ", failed from F=" + v.failurePoint() + " (read-only)" : "")
                    + ", pending writes " + v.pendingSeqs().size(), Duration.ofSeconds(5));
        } catch (IllegalStateException e) {
            engine = "engine not answering: " + e.getMessage();
        }
        return "stage: " + stage.status() + "\nengine: " + engine + "\ncredits: " + server.creditSnapshot();
    }
}
