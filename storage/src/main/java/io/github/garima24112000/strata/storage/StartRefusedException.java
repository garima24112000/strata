package io.github.garima24112000.strata.storage;

import java.io.IOException;

/**
 * The server must not start on this directory. Nothing in it was changed. The message says why, in words for the
 * person who runs the server.
 */
public class StartRefusedException extends IOException {
    private static final long serialVersionUID = 1L;

    public StartRefusedException(String message) {
        super(message);
    }
}
