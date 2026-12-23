package io.github.garima24112000.strata.storage;

import java.io.IOException;

/** One write, as the log sees it: a place in the order, a time, and effects that are only bytes here. */
public interface LogRecord {
    /** The previous record's seq plus 1. */
    long seq();

    /** Never less than the previous record's time. */
    long time();

    /** How many effects there are, at least 1. */
    int count();

    /** Exactly how many bytes {@link #writeEffects} will write. */
    int effectBytes();

    void writeEffects(RecordOutput out) throws IOException;
}
