package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.LogSettings;
import io.github.garima24112000.strata.storage.RealDirectory;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;

/**
 * Every record in a log directory, for the server's crash harness.
 *
 * @param times seq to time
 * @param effects seq to what the record changes
 */
public record LogRecords(TreeMap<Long, Long> times, TreeMap<Long, List<Effect>> effects) {

    /** {@code directory} is recovered by this, so give it a copy. */
    public static LogRecords of(Path directory) throws IOException {
        LogRecords records = new LogRecords(new TreeMap<>(), new TreeMap<>());
        try (RealDirectory opened = RealDirectory.open(directory, warning -> { })) {
            WriteAheadLog.open(opened, LogSettings.DEFAULT, (seq, time, count, effects) -> {
                records.times.put(seq, time);
                records.effects.put(seq, EffectCodec.read(seq, count, effects));
            }).writer().close();
        }
        return records;
    }
}
