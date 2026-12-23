package io.github.garima24112000.strata.storage;

import java.util.Locale;
import java.util.regex.Pattern;

/** Names and sizes of the write-ahead log, format version 1 (ADR-004, sections 1 and 2). */
final class LogFormat {
    static final int VERSION = 1;

    private static final Pattern LOG_NAME = Pattern.compile("wal-\\d{19}\\.log");
    private static final String TEMPORARY = ".tmp";

    private LogFormat() {
    }

    /** Sorting these names is sorting by seq. */
    static String logName(long firstSeq) {
        return String.format(Locale.ROOT, "wal-%019d.log", firstSeq);
    }

    static boolean isLogName(String name) {
        return LOG_NAME.matcher(name).matches();
    }

    /** The name a file has while it is being rewritten. */
    static String temporaryName(String logName) {
        return logName + TEMPORARY;
    }

    static boolean isTemporaryName(String name) {
        return name.endsWith(TEMPORARY) && isLogName(name.substring(0, name.length() - TEMPORARY.length()));
    }
}
