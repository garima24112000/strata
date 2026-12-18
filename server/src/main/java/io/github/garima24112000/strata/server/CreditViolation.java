package io.github.garima24112000.strata.server;

/**
 * More credit was returned than was taken: a bug in accounting. The server stops rather than run
 * with wrong limits (ADR-002, section 4).
 */
public final class CreditViolation extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    CreditViolation(String message) {
        super(message);
    }
}
