package io.github.garima24112000.strata.engine;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import javax.management.ObjectName;

/**
 * What the memtables cost the executor (ADR-011, section 13, question 1). Test code only, run by {@code scripts/bench-memtable.sh}. Not a test.
 *
 * <p>{@code on} and {@code off}: the executor's time for each command, as {@link ExecutorCostBench} measures it: every command is queued
 * before the executor may run, and each write commits at once. There is no network and no log, so nothing hides the memtables' share.
 * The limits are the production ones. Every {@value #DROP_EVERY} commands all frozen memtables but the newest are dropped, as
 * flushes would. Prints one line for each case: the median of the measured rounds, then each of them.
 *
 * <p>{@code heap}: the live heap that the memtables add to the same data in the in-memory map, which shares keys and values with
 * them, for each entry, and what the entry is charged.
 */
public final class MemtableCostBench {
    private static final int COMMANDS = 500_000;
    private static final int WARM_UP = 2;
    private static final int ROUNDS = 7;
    private static final int DROP_EVERY = 50_000;
    private static final int ENTRIES = 200_000;

    private MemtableCostBench() {
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("heap")) {
            heap("string, new keys", i -> set(i, 10));
            heap("list, new keys, one element", i -> push(i, 10));
            heap("list, 1,000 keys, one element at a time", i -> push(i % 1_000, 10));
            heap("hash, new keys, one field", i -> field(i, 0, 10));
            heap("hash, 1,000 keys, one field at a time", i -> field(i % 1_000, i, 10));
            return;
        }
        MemtableLimits limits = args[0].equals("on") ? MemtableLimits.DEFAULT : null;
        SplittableRandom random = new SplittableRandom(1);
        time(args[0], "set-new", limits, i -> set(i, 100));
        time(args[0], "set-100k-keys", limits, i -> set(random.nextInt(100_000), 100));
        time(args[0], "rpush-1k-lists", limits, i -> push(random.nextInt(1_000), 100));
        time(args[0], "hset-1k-hashes", limits, i -> field(random.nextInt(1_000), random.nextInt(100), 100));
    }

    private static byte[] text(String prefix, long i) {
        return String.format(Locale.ROOT, "%s%010d", prefix, i).getBytes(StandardCharsets.US_ASCII);
    }

    private static Command set(long key, int length) {
        return new Command.Set(Key.of(text("key:", key)), new byte[length]);
    }

    private static Command push(long key, int length) {
        return new Command.Push(Key.of(text("list:", key)), false, new byte[][] {new byte[length]});
    }

    private static Command field(long key, long field, int length) {
        return new Command.HashSet(Key.of(text("hash:", key)), new Key[] {Key.of(text("f", field))}, new byte[][] {new byte[length]});
    }

    private static CommandExecutor executor(MemtableLimits limits, List<Throwable> fatals) {
        return new CommandExecutor(new ImmediateCommitStage(), fatals::add, ExecutorSettings.defaults(),
                StartState.empty().withMemtables(limits));
    }

    private static Session started(CommandExecutor executor) {
        Session[] holder = new Session[1];
        holder[0] = executor.openSession(() -> {
            while (holder[0].pollReleased() != null) {
                // replies are not needed
            }
        });
        executor.start();
        return holder[0];
    }

    private static void time(String mode, String name, MemtableLimits limits, LongFunction<Command> command) throws Exception {
        List<Double> rounds = new ArrayList<>();
        for (int round = 0; round < WARM_UP + ROUNDS; round++) {
            double nanos = round(limits, command);
            if (round >= WARM_UP) {
                rounds.add(nanos);
            }
        }
        List<Double> sorted = new ArrayList<>(rounds);
        sorted.sort(null);
        System.out.printf(Locale.ROOT, "%s\t%s\t%.1f\t%s%n", mode, name, sorted.get(ROUNDS / 2),
                rounds.stream().map(d -> String.format(Locale.ROOT, "%.1f", d)).toList());
    }

    private static double round(MemtableLimits limits, LongFunction<Command> command) throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        CommandExecutor executor = executor(limits, fatals);
        Session session = started(executor);
        CountDownLatch go = new CountDownLatch(1);
        executor.call(v -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        for (int i = 0; i < COMMANDS; i++) {
            executor.submit(session, command.apply(i));
            if (i % DROP_EVERY == 0) {
                executor.callWithMemtables((v, m) -> {
                    while (m != null && m.frozen().size() > 1) {
                        m.frozen().removeFirst();
                    }
                    return null;
                });
            }
        }
        System.gc(); // the queued commands are old before the clock starts, in both modes
        long start = System.nanoTime();
        go.countDown();
        executor.call(v -> null).get(120, TimeUnit.SECONDS);
        long elapsed = System.nanoTime() - start;
        executor.close();
        if (!fatals.isEmpty()) {
            throw new IllegalStateException("the executor stopped", fatals.getFirst());
        }
        return (double) elapsed / COMMANDS;
    }

    private static void heap(String name, LongFunction<Command> command) throws Exception {
        long without = liveAndCharged(null, command)[0];
        long[] with = liveAndCharged(new MemtableLimits(Long.MAX_VALUE, Long.MAX_VALUE), command);
        System.out.printf(Locale.ROOT, "heap\t%s\tadded %.1f\tcharged %.1f\tdata alone %.1f%n", name, (double) (with[0] - without) / ENTRIES,
                (double) with[1] / ENTRIES, (double) without / ENTRIES);
    }

    /** The live heap the commands leave, and what the active memtable is charged. */
    private static long[] liveAndCharged(MemtableLimits limits, LongFunction<Command> command) throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        try (CommandExecutor executor = executor(limits, fatals)) {
            Session session = started(executor);
            long before = liveHeap(executor);
            for (int i = 0; i < ENTRIES; i++) {
                executor.submit(session, command.apply(i));
            }
            long after = liveHeap(executor);
            long charge = executor.callWithMemtables((v, m) -> m == null ? 0L : m.active().charge()).get(60, TimeUnit.SECONDS);
            if (!fatals.isEmpty()) {
                throw new IllegalStateException("the executor stopped", fatals.getFirst());
            }
            return new long[] {after - before, charge};
        }
    }

    /** All live objects, from the JVM's class histogram (see {@link ListMemoryBench}). */
    private static long liveHeap(CommandExecutor executor) throws Exception {
        executor.call(StoreView::lastAssigned).get(120, TimeUnit.SECONDS);
        String histogram = (String) ManagementFactory.getPlatformMBeanServer().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[] {new String[0]}, new String[] {String[].class.getName()});
        String total = histogram.lines().map(String::trim).filter(l -> l.startsWith("Total")).findFirst().orElseThrow();
        return Long.parseLong(total.split("\\s+")[2]);
    }
}
