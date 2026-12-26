package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.LogSettings;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/** Records made by the real executor, logs of them, and stores compared by content. */
final class LogKit {
    private LogKit() {
    }

    /** One file, whatever is written. */
    static final LogSettings ONE_FILE = new LogSettings(1L << 40, 1 << 16);
    static final int HEADER = 72;

    /** The records the executor makes of these commands, each executed 1 ms after the one before it. */
    static List<CommitRecord> records(Command... commands) {
        try (Harness h = new Harness()) {
            Client c = h.client();
            for (Command command : commands) {
                c.send(command);
                h.sync();
                h.clock.advance(1);
            }
            return h.submitted();
        }
    }

    /** A disk with a log of these records in one file. */
    static PowerLossDisk disk(List<CommitRecord> records) throws IOException {
        LogOnTestDisk log = new LogOnTestDisk(new PowerLossDisk(), ONE_FILE, LogOnTestDisk.NO_LIMIT, UnaryOperator.identity());
        append(log, records);
        return log.disk.afterProcessCrash();
    }

    /** Submits the records, and closes the log once they are committed. */
    static void append(LogOnTestDisk log, List<CommitRecord> records) {
        CommitStageContract.Recorder recorder = new CommitStageContract.Recorder();
        recorder.highestSubmitted.set(Long.MAX_VALUE);
        log.log.stage().start(recorder);
        records.forEach(log.log.stage()::submit);
        log.log.stage().close();
        assertEquals(List.of(), recorder.problems());
        assertEquals(0, recorder.failedFrom, () -> recorder.reports.toString());
        assertTrue(records.isEmpty() || recorder.lastCommitted == records.getLast().seq(), () -> recorder.reports.toString());
    }

    static String firstFile(PowerLossDisk disk) {
        return disk.list().stream().filter(name -> name.endsWith(".log")).findFirst().orElseThrow();
    }

    static DurableLog recover(PowerLossDisk disk, StartState base) throws IOException {
        DurableLog log = DurableLog.openIn(disk, ONE_FILE, LogLimits.of(LogLevel.ALWAYS, LogOnTestDisk.NO_LIMIT), null, LogClock.SYSTEM, base, warning -> { });
        assertEquals("", log.state().store().check());
        return log;
    }

    static DurableLog recover(PowerLossDisk disk) throws IOException {
        return recover(disk, StartState.empty());
    }

    /** What these records leave, applied as commits apply them. */
    static CommittedStore apply(List<CommitRecord> records) {
        CommittedStore store = new CommittedState();
        records.forEach(store::apply);
        return store;
    }

    /** Everything in a store as text: values, elements with their indexes, fields, generations and expiries. */
    static Map<String, String> content(CommittedStore store) {
        Map<String, String> all = new TreeMap<>();
        store.forEach((key, found) -> {
            StringBuilder text = new StringBuilder("at " + found.at() + ": ");
            if (found.list() != null) {
                ListHeader header = found.list();
                byte[][] elements = new byte[Math.toIntExact(header.length())][];
                store.range(key, header.generation(), header.head(), header.tail(), elements, 0);
                text.append(header);
                for (byte[] element : elements) {
                    text.append(' ').append(Key.of(element));
                }
            } else if (found.hash() != null) {
                List<String> fields = new ArrayList<>();
                store.fields(key, found.hash().generation(), (field, value) -> fields.add(field + "=" + Key.of(value)));
                fields.sort(null);
                text.append(found.hash()).append(fields);
            } else {
                text.append(Key.of(found.value()));
            }
            all.put(key.toString(), text.toString());
        });
        return all;
    }
}
