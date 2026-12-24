package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.nio.file.Path;
import java.util.TreeMap;

/** The time of every record in a log directory, for the server's crash harness. */
public final class LogTimes {
    private LogTimes() {
    }

    /** Seq to time. {@code directory} is recovered by this, so give it a copy. */
    public static TreeMap<Long, Long> of(Path directory) throws IOException {
        TreeMap<Long, Long> times = new TreeMap<>();
        try (RealDirectory opened = RealDirectory.open(directory, warning -> { })) {
            WriteAheadLog.open(opened, LogSettings.DEFAULT, (seq, time, count, effects) -> times.put(seq, time)).writer().close();
        }
        return times;
    }
}
