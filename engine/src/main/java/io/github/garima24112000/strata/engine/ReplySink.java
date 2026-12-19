package io.github.garima24112000.strata.engine;

/**
 * How the executor tells a connection that replies are ready (ADR-002, section 2). Called on the
 * executor thread after it adds released replies to the session's outbound queue; it must return
 * at once (wake a writer, or a selector), never write to a socket or wait.
 */
@FunctionalInterface
public interface ReplySink {

    /** One or more replies were released; take them with {@link Session#pollReleased()}. */
    void released();
}
