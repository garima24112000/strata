package io.github.garima24112000.strata.engine;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

/**
 * The executor's cost per command (step 4.1: the clock reading per command and the expiry-aware
 * lookup). Test code only; run with {@code ./gradlew -q :engine:executorCostBench}. Not a test.
 *
 * <p>Each case builds a fresh executor with {@link ImmediateCommitStage}, submits every command
 * before starting it (so the executor is never idle and never parks), starts it, and times from the
 * start until a {@code call} queued after the last command returns. That is the executor's work per
 * command (execution, commit application, reply release), without any network. Each case runs
 * {@code ROUNDS} times; the first round is warm-up and the median of the others is printed. Replies
 * are dropped as they are released, inside the session's sink.
 *
 * <p>Cases: {@code get-hit} (1,000,000 committed keys, then {@code GET} of random existing keys),
 * {@code set-new} ({@code SET} of new keys), {@code get-hit-px} and {@code set-new-px} (the same with every
 * key set with {@code PX 3600000}, so each lookup finds an expiring entry and each write adds one to
 * the volatile set), and {@code clock} (one {@code System.currentTimeMillis()} call, timed in a loop
 * on this thread). The first two and {@code clock} are the cases of the version run on the code
 * before step 4.1.
 */
public final class ExecutorCostBench {
    private static final int KEYS = 1_000_000;
    private static final int COMMANDS = 2_000_000;
    private static final int ROUNDS = 6;

    private ExecutorCostBench() {
    }

    public static void main(String[] args) throws Exception {
        System.out.printf(Locale.ROOT, "java %s, %d cores; %d commands per round, %d rounds (first is warm-up)%n",
                System.getProperty("java.version"), Runtime.getRuntime().availableProcessors(), COMMANDS, ROUNDS);
        byte[] value = "v".getBytes(StandardCharsets.UTF_8);
        report("get-hit", i -> new Command.Get(key(i % KEYS)), KEYS, value, true);
        report("set-new", i -> new Command.Set(key(KEYS + i), value), 0, value, false);
        report("get-hit-px", i -> new Command.Get(key(i % KEYS)), KEYS, value, true, HOUR);
        report("set-new-px", i -> px(key(KEYS + i), value), 0, value, false, HOUR);
        clock();
    }

    private static final long HOUR = 3_600_000;

    private static Command px(Key key, byte[] value) {
        return new Command.Set(key, value, Command.Condition.ALWAYS, HOUR, Command.TimeUnit.MILLISECONDS);
    }

    static Key key(long i) {
        return Key.of(("key:" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static void report(String name, LongFunction<Command> command, int preload, byte[] value, boolean shuffle)
            throws Exception {
        report(name, command, preload, value, shuffle, 0);
    }

    /** {@code preloadTtl}: the preloaded keys' PX, or 0 for none. */
    private static void report(String name, LongFunction<Command> command, int preload, byte[] value, boolean shuffle,
            long preloadTtl) throws Exception {
        List<Double> perCommand = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            perCommand.add(round(command, preload, value, shuffle, round, preloadTtl));
        }
        List<Double> measured = new ArrayList<>(perCommand.subList(1, perCommand.size()));
        measured.sort(null);
        System.out.printf(Locale.ROOT, "%-8s median %.1f ns/command (rounds after warm-up: %s)%n", name,
                measured.get(measured.size() / 2), measured.stream().map(d -> String.format(Locale.ROOT, "%.1f", d)).toList());
    }

    private static double round(LongFunction<Command> command, int preload, byte[] value, boolean shuffle, int round,
            long preloadTtl) throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        CommandExecutor executor = new CommandExecutor(new ImmediateCommitStage(), fatals::add);
        // Replies are dropped as they are released (on the executor thread), so they do not pile up.
        Session[] holder = new Session[1];
        Session session = executor.openSession(() -> drain(holder[0]));
        holder[0] = session;
        executor.start();
        for (int i = 0; i < preload; i++) {
            executor.submit(session, preloadTtl == 0 ? new Command.Set(key(i), value) : px(key(i), value));
        }
        executor.call(v -> null).get(60, TimeUnit.SECONDS);
        drain(session);
        // A second executor would be fairer, but the preloaded state must be in this one: so the
        // commands are queued behind a call that holds the executor until all are submitted.
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        executor.call(v -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        SplittableRandom random = new SplittableRandom(round);
        for (long i = 0; i < COMMANDS; i++) {
            executor.submit(session, command.apply(shuffle ? random.nextInt(KEYS) : (long) round * COMMANDS + i));
        }
        long start = System.nanoTime();
        go.countDown();
        executor.call(v -> null).get(120, TimeUnit.SECONDS);
        long elapsed = System.nanoTime() - start;
        drain(session);
        executor.close();
        if (!fatals.isEmpty()) {
            throw new IllegalStateException("the executor stopped", fatals.get(0));
        }
        return (double) elapsed / COMMANDS;
    }

    private static void drain(Session session) {
        while (session.pollReleased() != null) {
            // replies are not needed
        }
    }

    private static void clock() {
        long sink = 0;
        List<Double> runs = new ArrayList<>();
        for (int r = 0; r < ROUNDS; r++) {
            long start = System.nanoTime();
            for (int i = 0; i < 50_000_000; i++) {
                sink += System.currentTimeMillis();
            }
            runs.add((System.nanoTime() - start) / 50_000_000.0);
        }
        List<Double> measured = new ArrayList<>(runs.subList(1, runs.size()));
        measured.sort(null);
        System.out.printf(Locale.ROOT, "clock    median %.1f ns per System.currentTimeMillis() (%s; %d)%n",
                measured.get(measured.size() / 2), measured.stream().map(d -> String.format(Locale.ROOT, "%.1f", d)).toList(),
                sink & 1);
    }
}
