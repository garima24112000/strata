package io.github.garima24112000.strata.storage;

/**
 * A log that has been read and is ready for new records.
 *
 * @param lastSeq the seq of the last record, 0 if there is none
 * @param lastTime the time of the last record, 0 if there is none. No later record may have a lower one, nor one below
 *     {@link TableStore#clockFloor}
 * @param records how many records were read, those that the tables hold too included
 * @param cut the interrupted write that was cut, or null
 * @param tables where new tables go; the start has read those that are listed
 */
public record OpenedLog(LogWriter writer, long lastSeq, long lastTime, long records, LogCut cut, TableStore tables) {
}
