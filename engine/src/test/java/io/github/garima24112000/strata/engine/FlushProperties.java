package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.faults.RecordingDisk.Kind;
import io.github.garima24112000.strata.storage.TableFiles;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.statistics.Statistics;

/**
 * Random commands of every type with expiries, while memtables are frozen and their tables finish in a random order, with crashes and
 * starts in between (ADR-011, section 11). The model is a server that keeps everything in memory and never stops.
 */
class FlushProperties {
    private static final int COMMANDS = 60;

    @Property(tries = 300)
    void aServerWithTablesAnswersLikeOneWithout(@ForAll long seed) {
        String fromTables = TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            LogLevel level = random.nextInt(4) == 0 ? LogLevel.EVERYSEC : LogLevel.ALWAYS;
            // One to about six records in a memtable, three flushes at a time, and no gate: a held flush would close it for good.
            MemtableLimits limits = new MemtableLimits(1 + random.nextInt(4) * MemtableCharge.PER_KEY, Long.MAX_VALUE, 3, Integer.MAX_VALUE);
            ManualClock clock = ManualClock.frozenAt(Harness.START);
            boolean read = false;
            try (Harness model = new Harness(new ImmediateCommitStage(), Harness.settings(clock))) {
                Client expected = model.client();
                LogOnTestDisk log = LogOnTestDisk.create(level, limits);
                for (int start = 0; start < 4; start++) {
                    log = oneStart(log, start, level, clock, expected, random);
                    read |= log.log.checkpoint() > 0;
                }
                try (Harness last = new Harness(log.log.stage(), Harness.settings(clock), log.log.state())) {
                    same(last.client(), expected, reads(), "after the last start");
                }
            }
            return read ? "yes" : "no";
        });
        Statistics.label("a start read tables").collect(fromTables);
        Statistics.label("a start read tables").coverage(c -> c.check("yes").percentage(p -> p >= 70));
    }

    /** Commands until a crash. Returns what the next start finds. */
    private static LogOnTestDisk oneStart(LogOnTestDisk log, int start, LogLevel level, ManualClock clock, Client expected, Random random)
            throws Exception {
        TreeSet<Integer> held = new TreeSet<>();
        try (Harness h = new Harness(log.log.stage(), Harness.settings(clock), log.log.state())) {
            Client client = h.client();
            same(client, expected, reads(), "start " + start);
            for (int i = random.nextInt(COMMANDS); i > 0; i--) {
                switch (random.nextInt(8)) {
                    case 0 -> { // one of the next tables will not finish before others
                        int table = 1 + log.info().tables() + random.nextInt(6);
                        if (held.add(table)) {
                            log.gate.hold(Kind.FORCE, TableFiles.name(table));
                        }
                    }
                    case 1 -> {
                        if (!held.isEmpty()) {
                            int table = new ArrayList<>(held).get(random.nextInt(held.size()));
                            held.remove(table);
                            log.gate.release(Kind.FORCE, TableFiles.name(table));
                        }
                    }
                    case 2 -> clock.advance(random.nextInt(6));
                    default -> {
                    }
                }
                same(client, expected, List.of(ReplayProperties.command(random, start * COMMANDS + i)), "start " + start + ", command " + i);
            }
            if (random.nextBoolean()) {
                log.gate.release();
                FlushKit.awaitInstalled(log);
            }
            // At everysec a power failure may lose writes, and the model has them all.
            LogOnTestDisk next = log.restart(level == LogLevel.ALWAYS && random.nextBoolean());
            log.gate.release();
            assertEquals(List.of(), h.fatals);
            return next;
        }
    }

    private static List<Command> reads() {
        List<Command> reads = new ArrayList<>();
        for (String key : ReplayProperties.KEYS) {
            reads.addAll(List.of(Cmd.get(key), Cmd.lrange(key, 0, -1), Cmd.hgetall(key), Cmd.pttl(key)));
        }
        return reads;
    }

    private static void same(Client client, Client expected, List<Command> commands, String what) throws InterruptedException {
        for (Command command : commands) {
            assertEquals(reply(expected, command), reply(client, command), what + ": " + command);
        }
    }

    private static Object reply(Client client, Command command) throws InterruptedException {
        int before = client.replies().size();
        client.send(command);
        List<Reply> replies = client.awaitReplies(before + 1, Harness.LIMIT);
        Result result = replies.getLast().result();
        if (command instanceof Command.HashGetAll && result instanceof Result.Array array) { // in any order
            TreeSet<String> pairs = new TreeSet<>();
            for (int i = 0; i < array.values().length; i += 2) {
                pairs.add(Cmd.text(array.values()[i]) + "=" + Cmd.text(array.values()[i + 1]));
            }
            return pairs;
        }
        return result;
    }
}
