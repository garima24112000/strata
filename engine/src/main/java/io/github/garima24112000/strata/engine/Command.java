package io.github.garima24112000.strata.engine;

import java.util.List;
import java.util.Objects;

/**
 * A command in engine terms: names resolved, arguments as {@link Key}s and byte arrays, no RESP.
 * The server's codec builds these (ADR-002, section 2). Arrays passed in are owned by the engine
 * from then on and are never changed (ADR-003, section 1a).
 */
public sealed interface Command {

    /**
     * Whether the command may write data. Decides whether it needs pending-write credit (ADR-002,
     * section 4) and whether read-only mode rejects it (ADR-003, section 6).
     */
    default boolean writeClass() {
        return false;
    }

    /** {@code PING} or {@code PING message}; {@code message} is null for the first. */
    record Ping(byte[] message) implements Command {
    }

    /** {@code ECHO message}. */
    record Echo(byte[] message) implements Command {
        public Echo {
            Objects.requireNonNull(message, "message");
        }
    }

    /** {@code GET key}. */
    record Get(Key key) implements Command {
        public Get {
            Objects.requireNonNull(key, "key");
        }
    }

    /** {@code SET key value}, without options. */
    record Set(Key key, byte[] value) implements Command {
        public Set {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public boolean writeClass() {
            return true;
        }
    }

    /** {@code DEL key [key ...]}. */
    record Del(List<Key> keys) implements Command {
        public Del {
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("DEL needs at least one key");
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }
    }

    /** {@code EXISTS key [key ...]}; a key named twice counts twice, as in Redis (compat.sh: exists-repeated). */
    record Exists(List<Key> keys) implements Command {
        public Exists {
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("EXISTS needs at least one key");
            }
        }
    }

    /** {@code QUIT}: replies {@code +OK}, after which the connection closes. */
    record Quit() implements Command {
    }

    /**
     * A request the codec could not turn into a command (unknown command, wrong number of
     * arguments, unsupported option, protocol error). It still goes through the executor, so its
     * error reply keeps its place among the connection's replies (ADR-002, section 2).
     *
     * @param error the error text, starting with its code; client bytes in it went through
     *     {@code ErrorText.show}
     * @param closeConnection whether the connection closes after this reply (a protocol error)
     */
    record Reject(String error, boolean closeConnection) implements Command {
        public Reject {
            Objects.requireNonNull(error, "error");
        }
    }
}
