package io.github.garima24112000.strata.storage;

/** A table or the manifest holds bytes that were synced and are no longer right. Nothing was changed. */
public final class DamagedFileException extends StartRefusedException {
    private static final long serialVersionUID = 1L;

    private final String file;
    private final long offset;

    DamagedFileException(String file, long offset, String reason) {
        super(file + " is damaged at offset " + offset + ": " + reason + ". Nothing was changed.");
        this.file = file;
        this.offset = offset;
    }

    public String file() {
        return file;
    }

    public long offset() {
        return offset;
    }
}
