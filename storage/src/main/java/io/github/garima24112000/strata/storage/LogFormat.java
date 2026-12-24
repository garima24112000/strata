package io.github.garima24112000.strata.storage;

import java.util.Locale;
import java.util.regex.Pattern;

/** Names and sizes of the write-ahead log, format version 1 (ADR-004, sections 1 and 2). */
final class LogFormat {
    static final int VERSION = 1;
    static final int HEADER_BYTES = 64;

    /** The only record type so far. */
    static final byte WRITE = 1;

    static final int LENGTH_BYTES = 4;
    static final int CHECKSUM_BYTES = 4;
    static final int TAG_BYTES = 8;
    /** Type, seq, time, synced and count: the body up to the effects. */
    static final int BODY_FIXED_BYTES = 1 + 8 + 8 + 8 + 4;
    /** Everything in front of the effects. */
    static final int START_BYTES = LENGTH_BYTES + BODY_FIXED_BYTES;
    /** Everything behind them. */
    static final int END_BYTES = CHECKSUM_BYTES + TAG_BYTES;
    /** A {@code Delete} of an empty key: kind and length. */
    static final int MIN_EFFECT_BYTES = 5;
    static final int MIN_BODY_BYTES = BODY_FIXED_BYTES + MIN_EFFECT_BYTES;
    static final int MAX_BODY_BYTES = 136 << 20;
    static final int MIN_RECORD_BYTES = LENGTH_BYTES + MIN_BODY_BYTES + END_BYTES;
    /** What a record takes besides its effects. */
    static final int RECORD_OVERHEAD_BYTES = START_BYTES + END_BYTES;

    static final long DEFAULT_SEGMENT_BYTES = 64L << 20;
    static final int BUFFER_BYTES = 4 << 20;

    private static final Pattern LOG_NAME = Pattern.compile("wal-\\d{19}\\.log");
    private static final String TEMPORARY = ".tmp";

    private LogFormat() {
    }

    /** Sorting these names is sorting by seq. */
    static String logName(long firstSeq) {
        return String.format(Locale.ROOT, "wal-%019d.log", firstSeq);
    }

    static long firstSeqOf(String logName) {
        return Long.parseLong(logName.substring(4, 23));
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
