package io.github.garima24112000.strata.storage;

import java.io.IOException;

/** Gets the entries of a table in their order, when it is written and when it is read. */
@FunctionalInterface
public interface TableEntryHandler {
    void entry(TableEntry entry) throws IOException;
}
