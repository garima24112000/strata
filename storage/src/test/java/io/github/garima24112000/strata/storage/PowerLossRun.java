package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.DiskState;
import io.github.garima24112000.strata.faults.PowerCut;
import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A log on a simulated disk that notes what was appended and what was known to be synced, and the check of what a start finds
 * after a power failure: the records in order up to some point, all that were synced among them, and a log that can go on.
 */
final class PowerLossRun {
    /** A start has ended; these records are in the log, and on the disk. */
    private record Begun(List<Rec> records) {
    }

    private record Appended(Rec record) {
    }

    /** What {@link LogWriter#synced} said. */
    private record Synced(long seq) {
    }

    /** What may and must be found after a power failure. */
    record Expected(List<Rec> written, int synced) {
    }

    final PowerLossDisk disk;
    private final LogSettings settings;
    /** What was on the disk before its record begins; all of it was synced. */
    private final List<Rec> before;
    private LogWriter writer;
    private List<Rec> records;

    PowerLossRun(PowerLossDisk disk, LogSettings settings, List<Rec> before) {
        this.disk = disk;
        this.settings = settings;
        this.before = before;
    }

    void start() throws IOException {
        Started started = TestLog.start(disk, settings);
        writer = started.writer();
        records = new ArrayList<>(started.records());
        disk.note(new Begun(started.records()));
    }

    /** The next record; {@code fill} makes it differ from another one of the same seq. */
    void append(int size, int fill) throws IOException {
        byte[] effects = new byte[size];
        Arrays.fill(effects, (byte) fill);
        Rec record = new Rec(records.size() + 1, 1001 + records.size(), 1, effects);
        disk.note(new Appended(record));
        records.add(record);
        writer.append(record);
    }

    /** What this run found and appended so far. */
    List<Rec> records() {
        return List.copyOf(records);
    }

    void flush() throws IOException {
        writer.flush();
    }

    void sync() throws IOException {
        writer.flush();
        writer.sync();
        disk.note(new Synced(writer.synced().seq()));
    }

    /** The same log after a process crash, before the next start. */
    PowerLossRun crash() {
        return new PowerLossRun(disk.afterProcessCrash(), settings, before);
    }

    Expected expectedAt(PowerCut cut) {
        List<Rec> written = new ArrayList<>(before);
        int synced = before.size();
        for (Object note : cut.notes()) {
            switch (note) {
                case Begun begun -> {
                    written = new ArrayList<>(begun.records());
                    synced = written.size();
                }
                case Appended appended -> written.add(appended.record());
                case Synced known -> synced = Math.max(synced, (int) known.seq());
                default -> throw new AssertionError(note);
            }
        }
        return new Expected(written, synced);
    }

    /** All states at every place where a power failure can come. Returns how many there were. */
    int checkAllStates() {
        int[] states = {0};
        disk.forEachCut(cut -> {
            Expected expected = expectedAt(cut);
            cut.all(state -> {
                check(state, expected);
                states[0]++;
            });
        });
        return states[0];
    }

    /** Checks one state, with a start, a synced write, another power failure and a second start. Returns what the first start found. */
    List<Rec> check(DiskState state, Expected expected) {
        try {
            PowerLossDisk next = state.disk();
            Started started = TestLog.start(next, settings);
            List<Rec> found = started.records();
            assertTrue(found.size() <= expected.written().size(), state::what);
            assertEquals(expected.written().subList(0, found.size()), found, state::what);
            assertTrue(found.size() >= expected.synced(),
                    () -> found.size() + " records found, but " + expected.synced() + " were synced: " + state);
            started.append(100, 1);
            started.writer().sync();
            List<Rec> after = new ArrayList<>(found);
            after.add(Rec.of(found.size() + 1, 100));
            // Every other time is 1000 + seq, so the record above can follow.
            assertEquals(after, TestLog.start(next.afterPowerLoss(), settings).records(), () -> "the second start: " + state);
            return found;
        } catch (IOException e) {
            throw new AssertionError("a start refused: " + state, e);
        }
    }

    /**
     * Checks a state in which synced bytes were destroyed: what ADR-004, section 8, says, worked out from the bytes. The
     * first record that has changed is cut, or stops the start if a later one, whose tag is still right, says it had been synced.
     */
    void checkHarmed(DiskState harmed, DiskState good) {
        String last = harmed.files().keySet().stream().filter(LogFormat::isLogName).reduce((a, b) -> b).orElseThrow();
        String damagedFile = harmed.files().entrySet().stream()
                .filter(file -> !Arrays.equals(file.getValue(), good.files().get(file.getKey()))).map(Map.Entry::getKey).findFirst().orElse(null);
        if (damagedFile == null) {
            return; // garbage that happens to be the right bytes
        }
        assertEquals(last, damagedFile, "only the last file has unsynced data");
        byte[] before = good.files().get(last);
        byte[] after = harmed.files().get(last);
        String expected = Arrays.equals(before, 0, TestLog.HEADER, after, 0, TestLog.HEADER) ? null : "stop at 0";
        long firstBad = 0;
        long seq = LogFormat.firstSeqOf(last);
        ByteBuffer in = ByteBuffer.wrap(before);
        for (int at = TestLog.HEADER; at < before.length; seq++) {
            int end = at + 4 + in.getInt(at) + 12;
            if (firstBad == 0 && !Arrays.equals(before, at, end, after, at, end)) {
                firstBad = seq;
                expected = expected == null ? "cut at " + at : expected;
            } else if (firstBad > 0 && expected.startsWith("cut") && in.getLong(at + 21) >= firstBad
                    && Arrays.equals(before, at, at + 33, after, at, at + 33) && Arrays.equals(before, end - 12, end, after, end - 12, end)) {
                expected = expected.replace("cut", "stop");
            }
            at = end;
        }
        String found;
        try {
            Started started = TestLog.start(harmed.disk(), settings);
            assertEquals(TestLog.start(good.disk(), settings).records().subList(0, started.records().size()), started.records());
            found = "cut at " + started.log().cut().offset();
        } catch (DamagedLogException e) {
            found = "stop at " + e.offset();
        } catch (StartRefusedException e) { // garbage in the place of the format version: the start cannot know better
            assertTrue(e.getMessage().contains("has format version"), e::getMessage);
            found = "stop at 0";
        } catch (IOException e) {
            throw new AssertionError(harmed.what(), e);
        }
        assertEquals(expected, found, harmed::what);
    }
}
