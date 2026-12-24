package io.github.garima24112000.strata.storage;

/**
 * A log that has been read and is ready for new records.
 *
 * @param lastSeq the seq of the last record, 0 if there is none
 * @param lastTime the time of the last record, 0 if there is none; no later record may have a lower one
 * @param records how many records were read
 * @param cut the interrupted write that was cut, or null
 */
public record OpenedLog(LogWriter writer, long lastSeq, long lastTime, long records, LogCut cut) {
}
