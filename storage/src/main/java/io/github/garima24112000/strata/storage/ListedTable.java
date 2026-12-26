package io.github.garima24112000.strata.storage;

/**
 * What the manifest says about one table (ADR-011, section 4). A table that differs in any of it is not the one that was listed.
 *
 * @param minSeq the first seq the table covers
 * @param maxSeq the last one
 * @param footerChecksum the CRC32C that stands in its footer
 */
public record ListedTable(long number, long bytes, long minSeq, long maxSeq, long fileValue, int footerChecksum) {
    String name() {
        return TableFormat.tableName(number);
    }
}
