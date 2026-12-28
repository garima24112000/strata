package io.github.garima24112000.strata.storage;

import java.io.IOException;

/** What goes into a new table (ADR-011, section 10): the changes of one unbroken range of seqs. */
public interface TableContent {
    /** The first seq it covers, whether or not an entry has it. */
    long minSeq();

    /** The last one. */
    long maxSeq();

    /** The time of the record at {@link #maxSeq}. */
    long timeOfMaxSeq();

    /** Gives every entry to {@code out}, in the order of a table ({@link TableEntry}). */
    void writeTo(TableEntryHandler out) throws IOException;
}
