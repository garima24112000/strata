package io.github.garima24112000.strata.engine;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.management.ObjectName;

/**
 * Memory per key with and without an expiry (ADR-009, section 4, "Memory per key"; step 4.1). Test
 * code only; run with {@code ./gradlew -q :engine:expiryMemoryBench}. Not a test.
 *
 * <p>Two executors in turn, each with {@link ImmediateCommitStage}, each given 1,000,000 keys
 * {@code key:<i>} with the value {@code v}: one with plain {@code SET}, one with {@code SET ... PX
 * 3600000}. After each, a class histogram of the live heap (the JVM's {@code GC.class_histogram},
 * which runs a full GC first) is printed for the classes that hold the store, and the totals. The
 * executor stays alive while the histogram is taken.
 */
public final class ExpiryMemoryBench {
    private static final int KEYS = 1_000_000;

    private ExpiryMemoryBench() {
    }

    public static void main(String[] args) throws Exception {
        System.out.printf(Locale.ROOT, "java %s; %,d keys per case%n", System.getProperty("java.version"), KEYS);
        long plain = measure("no expiry", false);
        long expiring = measure("PX 3600000", true);
        System.out.printf(Locale.ROOT, "live heap: no expiry %,d bytes, with expiry %,d bytes; difference %.1f bytes per key%n",
                plain, expiring, (double) (expiring - plain) / KEYS);
    }

    private static long measure(String name, boolean expiry) throws Exception {
        byte[] value = "v".getBytes(StandardCharsets.UTF_8);
        CommandExecutor executor = new CommandExecutor(new ImmediateCommitStage(), t -> t.printStackTrace());
        Session[] holder = new Session[1];
        holder[0] = executor.openSession(() -> {
            while (holder[0] != null && holder[0].pollReleased() != null) {
                // replies are not needed
            }
        });
        executor.start();
        for (int i = 0; i < KEYS; i++) {
            Key key = Key.of(("key:" + i).getBytes(StandardCharsets.UTF_8));
            executor.submit(holder[0], expiry
                    ? new Command.Set(key, value, Command.Condition.ALWAYS, 3_600_000, Command.TimeUnit.MILLISECONDS)
                    : new Command.Set(key, value));
        }
        int[] counts = executor.call(v -> new int[] {v.committed().size(), v.volatileCount()}).get(120, TimeUnit.SECONDS);
        // committed() copies the map; drop the copy before the histogram.
        String histogram = (String) ManagementFactory.getPlatformMBeanServer().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[] {new String[0]}, new String[] {String[].class.getName()});
        System.out.printf(Locale.ROOT, "%n== %s: %,d committed keys, %,d with an expiry%n", name, counts[0], counts[1]);
        long total = 0;
        for (String line : histogram.split("\n")) {
            String t = line.trim();
            if (t.startsWith("Total")) {
                String[] parts = t.split("\\s+");
                total = Long.parseLong(parts[2]);
                System.out.println(t);
            } else if (t.contains("ExpiringValue") || t.contains("HashMap$Node") || t.contains("engine.Key ")
                    || t.endsWith("[B (java.base@" + Runtime.version().feature() + ")") || t.matches(".*\\[B\\s.*")
                    || t.contains("HashMap$Node;") || t.contains("[Lio.github")) {
                System.out.println(t);
            }
        }
        executor.close();
        return total;
    }
}
