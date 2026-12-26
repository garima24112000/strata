package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * The tables of a directory: writes new ones and replaces the manifest that lists them (ADR-011, section 6, steps 1 to 7). What it
 * holds after a start is made by {@link WriteAheadLog}.
 *
 * <p>Several threads may {@link #write} at a time; one at a time may {@link #install}. The first failure of either is final: neither may
 * be called again until a restart (section 9). After an install the log can be shortened ({@link LogWriter#deleteThrough}, steps 8 and 9).
 */
public final class TableStore {
    private final Directory directory;
    private final long logId;
    private final AtomicLong nextNumber;
    /** The size of every table written, installed or not. */
    private final AtomicLong writtenBytes;
    /** The one on the disk, or null before the first. */
    private volatile Manifest manifest;

    TableStore(Directory directory, long logId, long nextNumber, Manifest manifest) {
        this.directory = directory;
        this.logId = logId;
        this.nextNumber = new AtomicLong(nextNumber);
        this.manifest = manifest;
        this.writtenBytes = new AtomicLong(tableBytes());
    }

    /** The number of a new table. Numbers only grow. */
    public long newNumber() {
        return nextNumber.getAndIncrement();
    }

    /**
     * Steps 1 to 3: writes a table and syncs it, then its name. It counts only once it is installed. All its writes must be synced in
     * the log (T-1).
     *
     * @param stopped asked before each step
     * @return null if it was stopped; then a part of the table may be there, which the next start removes
     */
    public ListedTable write(long number, TableContent content, BooleanSupplier stopped) throws IOException {
        if (stopped.getAsBoolean()) {
            return null;
        }
        ListedTable table;
        try (TableWriter writer = TableWriter.create(directory, TableHeader.forNewTable(logId, number), content.minSeq(),
                content.maxSeq(), content.timeOfMaxSeq(), TableWriter.BUFFER_BYTES)) {
            content.writeTo(writer::add);
            writer.end();
            if (stopped.getAsBoolean()) {
                return null;
            }
            table = writer.sync();
        }
        if (stopped.getAsBoolean()) {
            return null;
        }
        writtenBytes.addAndGet(table.bytes());
        directory.sync();
        return table;
    }

    /**
     * Steps 4 to 7: lists more tables. When this returns, the checkpoint is the last one's last seq, also after a power failure.
     *
     * @param tables written by {@link #write}; the first one begins where the checkpoint ends, and there is no gap between them (T-3)
     * @param timeOfCheckpoint the time of the record at the last one's last seq
     * @param clockFloor no later record may have a lower time, because an expired entry was dropped by comparing it with this one
     *     (section 7)
     */
    public void install(List<ListedTable> tables, long timeOfCheckpoint, long clockFloor) throws IOException {
        Manifest old = manifest;
        List<ListedTable> all = new ArrayList<>(old == null ? List.of() : old.tables());
        all.addAll(tables);
        Manifest next = new Manifest(old == null ? 1 : old.edition() + 1, logId, all.getLast().maxSeq(), timeOfCheckpoint,
                Math.max(clockFloor, clockFloor()), nextNumber.get(), all);
        next.replaceIn(directory);
        manifest = next;
    }

    /** K: every write up to it is in the tables, and safe there. 0 if there are none. */
    public long checkpoint() {
        Manifest now = manifest;
        return now == null ? 0 : now.checkpoint();
    }

    /** How many tables the manifest lists. */
    public int tables() {
        Manifest now = manifest;
        return now == null ? 0 : now.tables().size();
    }

    /** The size of the tables that the manifest lists. */
    public long tableBytes() {
        Manifest now = manifest;
        return now == null ? 0 : now.tables().stream().mapToLong(ListedTable::bytes).sum();
    }

    /** What all tables take on the disk, also those that are not listed yet. */
    public long writtenBytes() {
        return writtenBytes.get();
    }

    /** The lowest time that the clock of the next start may show. */
    public long clockFloor() {
        Manifest now = manifest;
        return now == null ? 0 : Math.max(now.clockFloor(), now.timeOfCheckpoint());
    }
}
