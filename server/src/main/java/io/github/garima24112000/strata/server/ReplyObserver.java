package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Reply;

/**
 * Sees every reply a writer takes from its outbound queue, in order, before it is written or
 * discarded. Tests use it to rebuild the history from each reply's seq and position; the
 * production server has none.
 */
@FunctionalInterface
public interface ReplyObserver {
    ReplyObserver NONE = (connectionId, command, reply) -> { };

    /** Called on the connection layer's thread (the writer, or the event loop); must not block. */
    void replied(long connectionId, Command command, Reply reply);
}
