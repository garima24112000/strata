package io.github.garima24112000.strata.engine;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.management.ObjectName;

/**
 * What a held 1,048,575-element {@code MGET} reply of small values costs in heap, and how long the
 * executor takes to build it (ADR-009, section 7a; step 4.2). Test code only; run with
 * {@code ./gradlew -q :engine:mgetMemoryBench}. Not a test.
 *
 * <p>An executor with {@link ImmediateCommitStage} is given 1,048,575 keys {@code k<i>} with the
 * value {@code v}. A class histogram of the live heap (the JVM's {@code GC.class_histogram}, which
 * runs a full GC first) is taken before and after one {@code MGET} of every key, with its reply held
 * by the test: the difference is what the reply costs. Then {@code MGET} runs {@code RUNS} more
 * times, each alone on the executor, and the time from its submission to its reply is printed
 * (the executor's work only: no encoding, no socket).
 */
public final class MgetMemoryBench {
    private static final int KEYS = 1_048_575;
    private static final int RUNS = 7;

    private MgetMemoryBench() {
    }

    public static void main(String[] args) throws Exception {
        System.out.printf(Locale.ROOT, "java %s; %,d keys, value \"v\"%n", System.getProperty("java.version"), KEYS);
        CommandExecutor executor = new CommandExecutor(new ImmediateCommitStage(), Throwable::printStackTrace);
        List<Reply> held = new ArrayList<>();
        Session[] holder = new Session[1];
        holder[0] = executor.openSession(() -> {
            Reply r;
            while (holder[0] != null && (r = holder[0].pollReleased()) != null) {
                synchronized (held) {
                    held.add(r);
                    held.notifyAll();
                }
            }
        });
        executor.start();
        byte[] value = "v".getBytes(StandardCharsets.UTF_8);
        List<Key> keys = new ArrayList<>(KEYS);
        for (int i = 0; i < KEYS; i++) {
            Key key = Key.of(("k" + i).getBytes(StandardCharsets.UTF_8));
            keys.add(key);
            executor.submit(holder[0], new Command.Set(key, value));
        }
        executor.call(v -> null).get(120, TimeUnit.SECONDS);
        synchronized (held) {
            held.clear();
        }
        Command mget = new Command.Mget(keys);
        long before = histogram("before the MGET (store and the command's key list)");
        Reply reply = run(executor, holder[0], mget, held);
        long after = histogram("with one MGET reply held");
        Result.Array array = (Result.Array) reply.result();
        long nils = Arrays.stream(array.values()).filter(v -> v == null).count();
        System.out.printf(Locale.ROOT, "reply: %,d elements, %,d nil; held reply costs %,d bytes (%.2f bytes per element)%n",
                array.size(), nils, after - before, (double) (after - before) / KEYS);
        reply = null;
        array = null;
        long[] micros = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            run(executor, holder[0], mget, held);
            micros[i] = (System.nanoTime() - start) / 1_000;
        }
        long[] sorted = micros.clone();
        Arrays.sort(sorted);
        System.out.printf(Locale.ROOT, "executor time per MGET of %,d keys, submission to reply, %d runs: %s us; median %,d us%n",
                KEYS, RUNS, Arrays.toString(micros), sorted[RUNS / 2]);
        executor.close();
    }

    private static Reply run(CommandExecutor executor, Session session, Command command, List<Reply> held)
            throws InterruptedException {
        synchronized (held) {
            held.clear();
        }
        executor.submit(session, command);
        synchronized (held) {
            while (held.isEmpty()) {
                held.wait(60_000);
            }
            return held.remove(0);
        }
    }

    private static long histogram(String title) throws Exception {
        String text = (String) ManagementFactory.getPlatformMBeanServer().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[] {new String[0]}, new String[] {String[].class.getName()});
        System.out.printf(Locale.ROOT, "%n== %s%n", title);
        long total = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Total")) {
                total = Long.parseLong(t.split("\\s+")[2]);
                System.out.println(t);
            } else if (t.contains("[[B") || t.matches(".*\\[B\\s.*") || t.contains("engine.Key ") || t.contains("HashMap$Node")
                    || t.contains("[Ljava.lang.Object") || t.contains("Result$Array")) {
                System.out.println(t);
            }
        }
        return total;
    }
}
