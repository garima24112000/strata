package io.github.garima24112000.strata.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * Opens a directory: reads the tables that its manifest lists and the log behind them, repairs the log's end, and gives the place to go
 * on writing (ADR-004, section 8; ADR-011, section 7).
 */
public final class WriteAheadLog {
    /** A log file and its header; the header is null if it is not a whole one, which only an empty last file may have. */
    private record Segment(String name, long size, SegmentHeader header) {
        long firstSeq() {
            return LogFormat.firstSeqOf(name);
        }

        boolean isEmpty() {
            return size <= LogFormat.HEADER_BYTES;
        }

        /**
         * For the last file: false if it is empty and does not have the header it was created with, because its creation was
         * interrupted. A whole header may be there all the same: a power failure can leave the freed block of a deleted
         * log file in a new one (ADR-005, section 1). Such a file has never held a record.
         *
         * @param before the file before it, or null
         */
        boolean canBeUsed(Segment before, long lastTime) {
            return !isEmpty() || header != null && header.firstSeq() == firstSeq() && header.timeFloor() == lastTime
                    && (before == null || header.log().equals(before.header().log()));
        }
    }

    private final Directory directory;
    private final LogSettings settings;

    private WriteAheadLog(Directory directory, LogSettings settings) {
        this.directory = directory;
        this.settings = settings;
    }

    /**
     * Locks the directory, gives everything in it to {@code handler}, and returns a log that is ready for the next record.
     * Nothing on the disk is changed, except the lock file, before everything has been read and found good.
     *
     * @param directory stays locked, also when this throws; the caller closes it
     * @throws StartRefusedException if the server must not start with this log
     */
    public static OpenedLog open(Directory directory, LogSettings settings, RecordHandler handler) throws IOException {
        directory.lock();
        return new WriteAheadLog(new GuardedDirectory(directory), settings).open(handler);
    }

    private OpenedLog open(RecordHandler handler) throws IOException {
        List<String> names = directory.list();
        Manifest manifest = Manifest.read(directory);
        long checkpoint = manifest == null ? 0 : manifest.checkpoint();
        long timeOfCheckpoint = manifest == null ? 0 : manifest.timeOfCheckpoint();

        List<String> logs = names.stream().filter(LogFormat::isLogName).toList();
        Segment unfinished = unfinishedBehind(checkpoint, timeOfCheckpoint, manifest, logs);
        if (unfinished != null) {
            logs = logs.subList(0, logs.size() - 1);
        }
        List<String> tables = names.stream().filter(TableFormat::isTableName).toList();
        if (logs.isEmpty() && (manifest != null || !tables.isEmpty())) {
            throw new StartRefusedException("there is " + (manifest != null ? Manifest.NAME : tables.getFirst())
                    + ", but no log file that can be used. No crash leaves this, so a file was removed. Nothing was changed.");
        }
        int begin = beginOfChain(logs, checkpoint);
        List<Segment> segments = readHeaders(logs.subList(begin, logs.size()), manifest);
        List<String> leftovers = logs.subList(0, begin); // the tables hold all that is in them; never read

        if (manifest != null) { // the newest first
            for (ListedTable table : manifest.tables().reversed()) {
                TableReader.read(directory, manifest.logId(), table, handler::entry);
            }
        }
        handler.tablesRead(checkpoint);

        SegmentReader reader = new SegmentReader((seq, time, count, effects) -> {
            if (seq > checkpoint) {
                handler.record(seq, time, count, effects);
            } else if (seq == checkpoint && time != timeOfCheckpoint) {
                throw new StartRefusedException("the log's record of seq " + seq + " has the time " + time + ", but " + Manifest.NAME
                        + " says " + timeOfCheckpoint + ". Nothing was changed.");
            }
        }, settings.bufferBytes());
        startReader(reader, segments, checkpoint, timeOfCheckpoint);
        LogCut cut = null;
        List<LogWriter.FinishedFile> finished = new ArrayList<>();
        Segment last = null;
        for (int i = 0; i < segments.size(); i++) {
            Segment segment = segments.get(i);
            if (i == segments.size() - 1 && !segment.canBeUsed(last, reader.lastTime())) {
                reader.checkStart(segment.name(), segment.firstSeq());
                unfinished = segment;
            } else {
                try (StorageFile file = directory.open(segment.name())) {
                    cut = reader.read(segment.name(), file, segment.size(), segment.header(), i < segments.size() - 1);
                }
                if (last != null) {
                    finished.add(new LogWriter.FinishedFile(last.name(), segment.firstSeq() - 1, last.size()));
                }
                last = segment;
            }
        }
        if (reader.lastSeq() < checkpoint) {
            throw new StartRefusedException("the log ends at seq " + reader.lastSeq() + ", but the tables hold everything up to seq "
                    + checkpoint + ", so the log had been longer. Nothing was changed.");
        }
        long goodBytes = last == null ? 0 : last.size() - (cut == null ? 0 : cut.bytes());
        checkRoom(goodBytes + (manifest == null ? 0 : manifest.encode().remaining()), names);

        // Everything has been read and is good. Only now may the disk be changed.
        for (String name : names) {
            if (LogFormat.isTemporaryName(name) || name.equals(Manifest.TEMPORARY)) {
                directory.delete(name);
            }
        }
        if (unfinished != null) {
            directory.delete(unfinished.name());
        }
        long nextTable = manifest == null ? 1 : manifest.nextTable();
        for (String table : tables) {
            nextTable = Math.max(nextTable, TableFormat.numberOf(table) + 1);
        }
        if (manifest != null) {
            // The one that was read may not be safe, and is not made safe by a later sync if the one after its rename had failed
            // (ADR-011, section 6, row 6-7). No log file may be deleted before this.
            manifest = new Manifest(manifest.edition() + 1, manifest.logId(), checkpoint, timeOfCheckpoint, manifest.clockFloor(),
                    nextTable, manifest.tables());
            manifest.replaceIn(directory);
        }
        SegmentHeader header;
        StorageFile file;
        if (last == null) {
            header = SegmentHeader.forNewFile(1, 0, LogIdentity.random());
            file = LogWriter.createSegment(directory, header);
            goodBytes = LogFormat.HEADER_BYTES;
        } else {
            header = SegmentHeader.forNewFile(last.firstSeq(), last.header().timeFloor(), last.header().log());
            file = rewrite(last.name(), header, goodBytes, reader.fileChecksum());
        }
        boolean ready = false;
        try {
            removeLeftovers(leftovers, tables, manifest);
            LogWriter writer = new LogWriter(directory, header, settings, file, finished, goodBytes, reader.lastSeq(), reader.lastTime());
            ready = true;
            return new OpenedLog(writer, reader.lastSeq(), reader.lastTime(), reader.records(), cut,
                    new TableStore(directory, header.log().logId(), nextTable, manifest));
        } finally {
            if (!ready) {
                file.close();
            }
        }
    }

    /**
     * The last file, if it is empty, would follow the checkpoint directly, and was not finished: then the file before it has the
     * record at the checkpoint, and must be read. Otherwise null; an unfinished file further on shows when the log is read.
     */
    private Segment unfinishedBehind(long checkpoint, long timeOfCheckpoint, Manifest manifest, List<String> logs) throws IOException {
        if (logs.isEmpty() || LogFormat.firstSeqOf(logs.getLast()) != checkpoint + 1) {
            return null;
        }
        Segment last = readHeader(logs.getLast(), true);
        boolean ofThisLog = manifest == null || !last.isEmpty() || last.header() != null && last.header().log().logId() == manifest.logId();
        return last.canBeUsed(null, timeOfCheckpoint) && ofThisLog ? null : last;
    }

    /** The place of the last file that begins at K + 1 or earlier. If none does, the first file, whose start is then refused. */
    private static int beginOfChain(List<String> logs, long checkpoint) {
        int begin = 0;
        for (int i = 0; i < logs.size(); i++) {
            if (LogFormat.firstSeqOf(logs.get(i)) <= checkpoint + 1) {
                begin = i;
            }
        }
        return begin;
    }

    private static void startReader(SegmentReader reader, List<Segment> chain, long checkpoint, long timeOfCheckpoint)
            throws DamagedLogException {
        if (chain.isEmpty() || chain.getFirst().firstSeq() > checkpoint) {
            reader.startAt(checkpoint, timeOfCheckpoint, checkpoint);
            return;
        }
        Segment first = chain.getFirst();
        long floor = first.header() == null ? 0 : first.header().timeFloor();
        if (floor > timeOfCheckpoint) {
            throw new DamagedLogException(first.name(), 0, first.firstSeq(), "its header says the time before it was " + floor
                    + ", but the later record at the checkpoint has the time " + timeOfCheckpoint);
        }
        reader.startAt(first.firstSeq() - 1, floor, checkpoint);
    }

    /**
     * Deletes log files whose records are all in tables, and tables that interrupted flushes left: every write in those is above the
     * checkpoint and in the log. Neither was read.
     */
    private void removeLeftovers(List<String> logs, List<String> tables, Manifest manifest) throws IOException {
        List<String> listed = manifest == null ? List.of() : manifest.tables().stream().map(ListedTable::name).toList();
        boolean removed = !logs.isEmpty();
        for (String log : logs) {
            directory.delete(log);
        }
        for (String table : tables) {
            if (!listed.contains(table)) {
                directory.delete(table);
                removed = true;
            }
        }
        if (removed) {
            directory.sync();
        }
    }

    private List<Segment> readHeaders(List<String> names, Manifest manifest) throws IOException {
        List<Segment> segments = new ArrayList<>();
        LogIdentity log = null;
        for (int i = 0; i < names.size(); i++) {
            Segment segment = readHeader(names.get(i), i == names.size() - 1);
            SegmentHeader header = segment.header();
            if (i < names.size() - 1 || !segment.isEmpty()) { // an empty last one is looked at in canBeUsed
                if (header.firstSeq() != segment.firstSeq()) {
                    throw new DamagedLogException(segment.name(), 0, segment.firstSeq(),
                            "its header says that it starts at seq " + header.firstSeq());
                }
                if (log != null && !log.equals(header.log())) {
                    throw new DamagedLogException(segment.name(), 0, segment.firstSeq(),
                            "the file belongs to another log than the files before it");
                }
                log = header.log();
                if (manifest != null && log.logId() != manifest.logId()) {
                    throw new StartRefusedException(Manifest.NAME + " belongs to another log than " + segment.name()
                            + ": files of two directories were mixed. Nothing was changed.");
                }
            }
            segments.add(segment);
        }
        return segments;
    }

    private Segment readHeader(String name, boolean isLast) throws IOException {
        try (StorageFile file = directory.open(name)) {
            long size = file.size();
            byte[] start = new byte[(int) Math.min(size, LogFormat.HEADER_BYTES)];
            SegmentReader.readFully(file, ByteBuffer.wrap(start), 0);
            int version = SegmentHeader.versionOf(start);
            boolean mayBeUnfinished = isLast && size <= LogFormat.HEADER_BYTES;
            if (version > LogFormat.VERSION && (!mayBeUnfinished || SegmentHeader.isWholeInAnyVersion(start))) {
                throw new StartRefusedException(name + " has format version " + version + "; this server knows versions up to "
                        + LogFormat.VERSION + ". Nothing was changed.");
            }
            SegmentHeader header = SegmentHeader.decode(start);
            // No record goes into a file before its header is synced, so a last file without a good header and with
            // nothing after it has never held one.
            if (header == null && !mayBeUnfinished) {
                throw new DamagedLogException(name, 0, LogFormat.firstSeqOf(name), "the file's header is damaged");
            }
            return new Segment(name, size, header);
        }
    }

    private void checkRoom(long needed, List<String> names) throws IOException {
        long usable = directory.usableBytes();
        for (String name : names) {
            if (usable < needed && LogFormat.isTemporaryName(name)) { // left by an interrupted start, and deleted before the copy
                try (StorageFile file = directory.open(name)) {
                    usable += file.size();
                }
            }
        }
        if (usable < needed) {
            throw new StartRefusedException("the start needs " + needed + " bytes to rewrite the last log file, and the disk has "
                    + usable + ": " + (needed - usable) + " bytes are missing. Nothing was changed.");
        }
    }

    /**
     * Copies the good bytes of the last file into a new file that takes its place. This cuts an interrupted write, and it
     * puts records on the disk that so far could only be read from the system's memory: after a failed sync the system
     * may count them as written (ADR-004, section 7).
     *
     * <p>The copy is another file, so it has a value of its own in its header, and its records get new tags. The blocks of the
     * original are free afterwards, and nothing in them can be taken for a record of the copy.
     */
    private StorageFile rewrite(String name, SegmentHeader header, long goodBytes, long expectedChecksum) throws IOException {
        String temporary = LogFormat.temporaryName(name);
        StorageFile copy = directory.create(temporary);
        boolean ready = false;
        try (StorageFile original = directory.open(name)) {
            CRC32C checksum = new CRC32C();
            RecordRetagger records = new RecordRetagger(header);
            byte[] buffer = new byte[settings.bufferBytes()];
            SegmentReader.readFully(original, ByteBuffer.wrap(buffer, 0, LogFormat.HEADER_BYTES), 0);
            checksum.update(buffer, 0, LogFormat.HEADER_BYTES);
            for (long at = LogWriter.writeFully(copy, header.encode(), 0); at < goodBytes; ) {
                int length = (int) Math.min(buffer.length, goodBytes - at);
                SegmentReader.readFully(original, ByteBuffer.wrap(buffer, 0, length), at);
                checksum.update(buffer, 0, length);
                records.retag(buffer, 0, length);
                at = LogWriter.writeFully(copy, ByteBuffer.wrap(buffer, 0, length), at);
            }
            if (checksum.getValue() != expectedChecksum) {
                throw new IOException(name + " gave different bytes when it was read a second time");
            }
            copy.force(true);
            directory.rename(temporary, name);
            directory.sync();
            ready = true;
            return copy;
        } finally {
            if (!ready) {
                copy.close();
            }
        }
    }
}
