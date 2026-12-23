package io.github.garima24112000.strata.storage;

/** The log holds a record that was synced and is no longer right, or a file is missing. Nothing was changed. */
public final class DamagedLogException extends StartRefusedException {
    private static final long serialVersionUID = 1L;

    private final String file;
    private final long offset;
    private final long expectedSeq;

    DamagedLogException(String file, long offset, long expectedSeq, String reason) {
        super("the log is damaged: " + file + ", offset " + offset + ", where seq " + expectedSeq + " should be: " + reason
                + ". Nothing was changed.");
        this.file = file;
        this.offset = offset;
        this.expectedSeq = expectedSeq;
    }

    public String file() {
        return file;
    }

    public long offset() {
        return offset;
    }

    public long expectedSeq() {
        return expectedSeq;
    }
}
