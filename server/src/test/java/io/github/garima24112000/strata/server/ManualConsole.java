package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Expiry;
import io.github.garima24112000.strata.engine.ManualClock;
import io.github.garima24112000.strata.engine.StoreView;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The manual server's console (ADR-003, section 8; ADR-009, section 9): one command per line controls
 * the commit stage, the executor's clock and active expiry.
 * An unknown or malformed command prints a message and changes nothing; it never stops the server.
 */
final class ManualConsole {
    static final String HELP = String.join("\n",
            "commands (one per line):",
            "  status            stage mode, commit point, last assigned seq, failure point, pending seqs,",
            "                    overlay keys with their seqs and expiries, held replies per connection,",
            "                    the executor's time and the volatile-set size, credits",
            "  pause             hold every write that is not yet committed",
            "  resume            commit everything held, then each write as it arrives",
            "  release [SEQ]     commit through SEQ (all held writes if no SEQ)",
            "  delay MS          wait MS milliseconds before each commit (running mode)",
            "  fail [SEQ]        fail from SEQ when commits reach it (now, from the first uncommitted seq, if no SEQ)",
            "  clock             the executor's time, the manual clock and the wall clock",
            "  clock freeze      stop the manual clock at its current time",
            "  clock advance MS  move it forward",
            "  clock back MS     move it backward (to watch the floor hold)",
            "  clock real        follow the wall clock again (the default); prints how long the executor's",
            "                    time will stand still (its floor minus the wall clock, 0 if none).",
            "                    The floor moves only when the executor reads the clock, so after clock",
            "                    advance send any command (PING will do) before clock real, or it can print 0.",
            "                    The time printed shrinks by the time you take to type: advance by an hour",
            "                    (clock advance 3600000) and it does not matter.",
            "  expire [N]        run N expiry slices now (1 if no N) and print what each removed",
            "  help              this text",
            "  quit              shut the server down and exit");

    private final ControllableCommitStage stage;
    private final StrataServer server;
    private final ManualClock clock;
    private final PrintStream out;

    ManualConsole(ControllableCommitStage stage, StrataServer server, ManualClock clock, PrintStream out) {
        this.stage = stage;
        this.server = server;
        this.clock = clock;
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
                case "clock" -> clock(words);
                case "expire" -> expire(words.length > 1 ? Integer.parseInt(words[1]) : 1);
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
                                + (e.getValue().deleted() ? " (delete)" : e.getValue().list() != null
                                        ? " (list of " + e.getValue().list().elements().size() + ")" : e.getValue().hash() != null
                                        ? " (hash of " + e.getValue().hash().fields().size() + ")" : " (" + e.getValue().value().length + " bytes)")
                                + (e.getValue().at() == Expiry.NONE ? "" : " expires at " + e.getValue().at()))
                        .toList()));
                List<String> held = new ArrayList<>();
                for (Connection c : connections) {
                    int n = v.heldReplies(c.session);
                    if (n > 0) {
                        held.add("connection " + c.id + ": " + n);
                    }
                }
                b.append("\nheld replies: ").append(listed(held));
                b.append("\nexecutor time: ").append(v.now()).append("; keys with an expiry (volatile set): ")
                        .append(v.volatileCount());
                return b.toString();
            }, Duration.ofSeconds(5));
        } catch (IllegalStateException e) {
            engine = "engine not answering: " + e.getMessage();
        }
        return "stage: " + stage.status() + "\nengine: " + engine + "\ncredits: " + server.creditSnapshot();
    }

    private void clock(String[] words) {
        String sub = words.length > 1 ? words[1].toLowerCase(Locale.ROOT) : "";
        switch (sub) {
            case "" -> { }
            case "freeze" -> clock.freeze();
            case "advance", "back" -> {
                if (words.length < 3) {
                    out.println("clock " + sub + " needs a number of milliseconds, for example: clock " + sub + " 1000");
                    return;
                }
                long ms = Long.parseLong(words[2]);
                if (sub.equals("advance")) {
                    clock.advance(ms);
                } else {
                    clock.back(ms);
                }
            }
            case "real" -> {
                clock.followWallClock();
                long floor = server.view(StoreView::now, Duration.ofSeconds(5));
                long still = Math.max(0, floor - System.currentTimeMillis());
                out.println("following the wall clock; the executor's time stands still for " + still
                        + " ms (its floor " + floor + " minus the wall clock, 0 if none)");
                return;
            }
            default -> {
                out.println("unknown clock command '" + words[1] + "'; type help");
                return;
            }
        }
        long now = server.view(StoreView::now, Duration.ofSeconds(5));
        out.println("executor time " + now + " (the floor of its readings; moves at the next command)"
                + "; manual clock " + (clock.isReal() ? "follows the wall clock" : "frozen at " + clock.peek())
                + "; wall clock " + System.currentTimeMillis());
    }

    private void expire(int n) {
        if (n < 1 || n > 1_000_000) {
            out.println("expire takes a number of slices from 1 to 1000000");
            return;
        }
        List<StoreView.Slice> slices;
        try {
            slices = server.executor.expireSlices(n).get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("interrupted");
            return;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            out.println("expiry slices failed: " + e);
            return;
        }
        long examined = slices.stream().mapToLong(StoreView.Slice::examined).sum();
        long removed = slices.stream().mapToLong(StoreView.Slice::removed).sum();
        long blocked = slices.stream().mapToLong(StoreView.Slice::blocked).sum();
        int left = server.view(StoreView::volatileCount, Duration.ofSeconds(5));
        out.println(n + " slice(s): examined " + examined + ", removed " + removed + ", blocked " + blocked
                + (n == 1 ? "" : " (most removed by one slice: "
                        + slices.stream().mapToInt(StoreView.Slice::removed).max().orElse(0) + ")")
                + "; keys with an expiry left: " + left);
    }

    private static String listed(List<String> items) {
        if (items.isEmpty()) {
            return "none";
        }
        String shown = String.join(", ", items.subList(0, Math.min(items.size(), LISTED)));
        return items.size() > LISTED ? shown + ", ... and " + (items.size() - LISTED) + " more" : shown;
    }
}
