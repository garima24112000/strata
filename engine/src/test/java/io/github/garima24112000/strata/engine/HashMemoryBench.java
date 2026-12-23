package io.github.garima24112000.strata.engine;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.management.ObjectName;

/**
 * Memory per hash field as the engine stores it (ADR-010, section 2; step 5.3). Test code only; run
 * with {@code ./gradlew -q :engine:hashMemoryBench}. Not a test.
 *
 * <p>Each case starts an executor, adds up the live objects, sends its commands, and adds them up again.
 * Every field name and value is a new array of 10 bytes (32 bytes on the heap each: a 16-byte header,
 * 10 bytes, padding). "Structure" is the total less those two arrays.
 */
public final class HashMemoryBench {
    private static final int ELEMENT_ARRAY = 64;

    private HashMemoryBench() {
    }

    public static void main(String[] args) throws Exception {
        System.out.printf(Locale.ROOT, "java %s%n", System.getProperty("java.version"));
        committed("one hash of 1,000,000, 1,000 per HSET", 1, 1_000_000, 1_000);
        committed("one hash of 786,432 (a full table), 1,024 per HSET", 1, 3 << 18, 1 << 10);
        committed("200,000 hashes of 5, one HSET each", 200_000, 5, 5);
        committed("200,000 hashes of 1", 200_000, 1, 1);
        pending(100_000);
    }

    private static void committed(String name, int keys, int length, int perPush) throws Exception {
        try (CommandExecutor executor = new CommandExecutor(new ImmediateCommitStage(), Throwable::printStackTrace)) {
            Session session = started(executor);
            long before = liveHeap(executor);
            push(executor, session, keys, length, perPush);
            print(name, liveHeap(executor) - before, (long) keys * length, keys);
        }
    }

    /** One-field HSETs of one hash, none of them committed. */
    private static void pending(int pushes) throws Exception {
        ControllableCommitStage stage = ControllableCommitStage.paused();
        try (CommandExecutor executor = new CommandExecutor(stage, Throwable::printStackTrace)) {
            Session session = started(executor);
            long before = liveHeap(executor);
            push(executor, session, 1, pushes, 1);
            print(String.format(Locale.ROOT, "%,d pending one-field HSETs, replies held", pushes),
                    liveHeap(executor) - before, pushes, 1);
            stage.releaseAll();
            executor.call(StoreView::commitPoint).get(60, TimeUnit.SECONDS);
        }
    }

    private static Session started(CommandExecutor executor) {
        Session[] holder = new Session[1];
        holder[0] = executor.openSession(() -> {
            while (holder[0] != null && holder[0].pollReleased() != null) {
                // replies are not needed
            }
        });
        executor.start();
        return holder[0];
    }

    private static void push(CommandExecutor executor, Session session, int keys, int length, int perPush) {
        for (int k = 0; k < keys; k++) {
            for (int i = 0; i < length; i += perPush) {
                Key[] fields = new Key[perPush];
                byte[][] values = new byte[perPush][];
                for (int j = 0; j < perPush; j++) {
                    fields[j] = Key.of(String.format(Locale.ROOT, "%010d", i + j).getBytes(StandardCharsets.US_ASCII));
                    values[j] = String.format(Locale.ROOT, "%010d", i + j).getBytes(StandardCharsets.US_ASCII);
                }
                executor.submit(session, new Command.HashSet(Key.of(("hash:" + k).getBytes(StandardCharsets.US_ASCII)), fields, values));
            }
        }
    }

    /**
     * The bytes of every live object after everything sent so far has executed: the total of the
     * JVM's class histogram, which runs a full collection first. Not "used heap": G1 counts whole
     * regions for a large array.
     */
    private static long liveHeap(CommandExecutor executor) throws Exception {
        executor.call(StoreView::lastAssigned).get(120, TimeUnit.SECONDS);
        String histogram = (String) ManagementFactory.getPlatformMBeanServer().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[] {new String[0]}, new String[] {String[].class.getName()});
        String total = histogram.lines().map(String::trim).filter(l -> l.startsWith("Total")).findFirst().orElseThrow();
        return Long.parseLong(total.split("\\s+")[2]);
    }

    private static void print(String name, long bytes, long elements, int keys) {
        System.out.printf(Locale.ROOT, "%s: %,d bytes; per field %.1f, structure only %.1f; per key %.1f%n", name, bytes,
                (double) bytes / elements, (double) bytes / elements - ELEMENT_ARRAY, (double) bytes / keys);
    }
}
