package io.github.garima24112000.strata.engine;

/** When the log reports a write as committed, and so when its reply may leave (ADR-004, section 5). */
public enum LogLevel {
    /** After the sync that covers its record. */
    ALWAYS,
    /** After its record was written. A second thread syncs about once a second (ADR-004, section 6). */
    EVERYSEC
}
