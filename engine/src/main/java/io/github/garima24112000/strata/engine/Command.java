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

    /**
     * The most a write-class command can stage (ADR-009, section 6), {@link WriteCharge}'s fixed part
     * included: its write credit is the larger of this and its request bytes, so a write never stages
     * more than it took. 0 for a command that is not write-class.
     */
    default long mostStagedBytes() {
        return 0;
    }

    /** {@code SET}'s condition (ADR-009, section 5). */
    enum Condition {
        /** No condition: always set. */
        ALWAYS,
        /** {@code NX}: only if the key is absent. */
        NX,
        /** {@code XX}: only if the key is present. */
        XX,
    }

    /** The unit of a relative time argument. */
    enum TimeUnit {
        SECONDS,
        MILLISECONDS,
    }

    /**
     * {@code SET key value [NX | XX] [EX seconds | PX milliseconds]}. {@code ttl} is the relative
     * time as sent (positive, checked by the codec), or 0 for none; the executor turns it into an
     * absolute expiry with its own time and checks it for overflow (ADR-009, section 5).
     */
    record Set(Key key, byte[] value, Condition condition, long ttl, TimeUnit unit) implements Command {
        public Set {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(condition, "condition");
            Objects.requireNonNull(unit, "unit");
            if (ttl < 0) {
                throw new IllegalArgumentException("ttl must be positive, or 0 for none: " + ttl);
            }
        }

        /** {@code SET key value}, without options. */
        public Set(Key key, byte[] value) {
            this(key, value, Condition.ALWAYS, 0, TimeUnit.MILLISECONDS);
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        @Override
        public long mostStagedBytes() {
            return WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) value.length + (ttl == 0 ? 0 : Long.BYTES);
        }
    }

    /**
     * {@code LPUSH key element [element ...]} ({@code left}) or {@code RPUSH} (ADR-010, section 5). The
     * elements are in the order sent: {@code LPUSH l a b} leaves b first.
     */
    record Push(Key key, boolean left, byte[][] elements) implements Command {
        public Push {
            Objects.requireNonNull(key, "key");
            if (elements.length == 0) {
                throw new IllegalArgumentException("a push needs at least one element");
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key, header, first index and elements (ADR-010, section 6). */
        @Override
        public long mostStagedBytes() {
            long bytes = WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) ListHeader.STAGED_BYTES + Long.BYTES;
            for (byte[] e : elements) {
                bytes += WriteCharge.PER_ELEMENT + e.length;
            }
            return bytes;
        }
    }

    /**
     * {@code LPOP key [count]} ({@code left}) or {@code RPOP key [count]}; {@code count} is
     * {@link #NO_COUNT} when none was sent, which changes the reply's shape (ADR-010, section 5).
     */
    record Pop(Key key, boolean left, long count) implements Command {
        public static final long NO_COUNT = -1;

        public Pop {
            Objects.requireNonNull(key, "key");
            if (count < NO_COUNT) {
                throw new IllegalArgumentException("count must not be negative: " + count);
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key and header, whatever the count. */
        @Override
        public long mostStagedBytes() {
            return WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) ListHeader.STAGED_BYTES;
        }
    }

    /** {@code LRANGE key start stop}: both ends included; a negative index counts from the end. */
    record ListRange(Key key, long start, long stop) implements Command {
        public ListRange {
            Objects.requireNonNull(key, "key");
        }
    }

    /** {@code LLEN key}. */
    record ListLength(Key key) implements Command {
        public ListLength {
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * {@code EXPIRE key seconds} or {@code PEXPIRE key milliseconds}: {@code amount} as sent (any
     * 64-bit integer); the executor checks its range with its own time (ADR-009, section 5).
     */
    record Expire(Key key, long amount, TimeUnit unit) implements Command {
        public Expire {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(unit, "unit");
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key and header: a list's or a hash's expiry is written with its whole header, and a list's is the larger (ADR-010, section 1). */
        @Override
        public long mostStagedBytes() {
            return WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) ListHeader.STAGED_BYTES;
        }
    }

    /** {@code PERSIST key}. */
    record Persist(Key key) implements Command {
        public Persist {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key and header: a list's or a hash's expiry is written with its whole header, and a list's is the larger (ADR-010, section 1). */
        @Override
        public long mostStagedBytes() {
            return WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) ListHeader.STAGED_BYTES;
        }
    }

    /**
     * {@code INCR key} (by 1), {@code DECR key} (by -1) or {@code INCRBY key increment} (ADR-009,
     * section 6). The stored value must be a strict integer; the result may not overflow; an absent
     * key counts as 0; an existing expiry is kept.
     */
    record Incr(Key key, long by) implements Command {
        /** The most digits a 64-bit integer takes, with its sign: {@code -9223372036854775808}. */
        public static final int MOST_DIGITS = 20;

        public Incr {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key, the longest result and an expiry kept from the old value (ADR-009, section 6). */
        @Override
        public long mostStagedBytes() {
            return WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) MOST_DIGITS + Long.BYTES;
        }
    }

    /**
     * {@code MGET key [key ...]}: each key's value or nil, at one time; a key named twice appears
     * twice (ADR-009, section 7).
     */
    record Mget(List<Key> keys) implements Command {
        public Mget {
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("MGET needs at least one key");
            }
        }
    }

    /**
     * {@code MSET key value [key value ...]}: the pairs as sent, a key named twice included. The
     * executor writes them as one write (one seq, one record, one reply), one {@link Effect.Put} per
     * distinct key with its last value and no expiry (ADR-009, section 7).
     */
    record Mset(List<Pair> pairs) implements Command {
        /** One key and the value sent with it. */
        public record Pair(Key key, byte[] value) {
            public Pair {
                Objects.requireNonNull(key, "key");
                Objects.requireNonNull(value, "value");
            }
        }

        public Mset {
            pairs = List.copyOf(pairs);
            if (pairs.isEmpty()) {
                throw new IllegalArgumentException("MSET needs at least one pair");
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Every pair's key and value: a repeated key only makes the write smaller. */
        @Override
        public long mostStagedBytes() {
            long bytes = WriteCharge.PER_WRITE;
            for (Pair p : pairs) {
                bytes += WriteCharge.PER_KEY + p.key().length() + (long) p.value().length;
            }
            return bytes;
        }
    }

    /**
     * {@code HSET key field value [field value ...]} (ADR-010, section 5): {@code fields[i]} takes
     * {@code values[i]}, in the order sent; a field named twice takes its last value.
     */
    record HashSet(Key key, Key[] fields, byte[][] values) implements Command {
        public HashSet {
            Objects.requireNonNull(key, "key");
            if (fields.length == 0 || fields.length != values.length) {
                throw new IllegalArgumentException("HSET needs a value for each of at least one field");
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key, header, fields and values: a repeated field only makes the write smaller. */
        @Override
        public long mostStagedBytes() {
            long bytes = WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) HashHeader.STAGED_BYTES;
            for (int i = 0; i < fields.length; i++) {
                bytes += WriteCharge.PER_FIELD + fields[i].length() + (long) values[i].length;
            }
            return bytes;
        }
    }

    /** {@code HGET key field}. */
    record HashGet(Key key, Key field) implements Command {
        public HashGet {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(field, "field");
        }
    }

    /** {@code HDEL key field [field ...]}; a field named twice counts once (ADR-010, section 5). */
    record HashDelete(Key key, List<Key> fields) implements Command {
        public HashDelete {
            Objects.requireNonNull(key, "key");
            fields = List.copyOf(fields);
            if (fields.isEmpty()) {
                throw new IllegalArgumentException("HDEL needs at least one field");
            }
        }

        @Override
        public boolean writeClass() {
            return true;
        }

        /** Key, header and the names of the fields. */
        @Override
        public long mostStagedBytes() {
            long bytes = WriteCharge.PER_WRITE + WriteCharge.PER_KEY + key.length() + (long) HashHeader.STAGED_BYTES;
            for (Key field : fields) {
                bytes += WriteCharge.PER_FIELD + field.length();
            }
            return bytes;
        }
    }

    /** {@code HGETALL key}: every field and its value, in no defined order (ADR-010, section 5). */
    record HashGetAll(Key key) implements Command {
        public HashGetAll {
            Objects.requireNonNull(key, "key");
        }
    }

    /** {@code HLEN key}. */
    record HashLength(Key key) implements Command {
        public HashLength {
            Objects.requireNonNull(key, "key");
        }
    }

    /** {@code TTL key} (seconds) or {@code PTTL key} (milliseconds). */
    record Ttl(Key key, TimeUnit unit) implements Command {
        public Ttl {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(unit, "unit");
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

        @Override
        public long mostStagedBytes() {
            long bytes = WriteCharge.PER_WRITE;
            for (Key k : keys) {
                bytes += WriteCharge.PER_KEY + k.length();
            }
            return bytes;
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

    /**
     * {@code DBSIZE} (ADR-010, section 7): the keys in the state at this position, pending writes
     * included; an expired key counts until it is removed, as in Redis.
     */
    record DbSize() implements Command {
    }

    /**
     * {@code INFO [section ...]} (ADR-010, section 7): committed state only, so it never waits.
     *
     * @param sections the sections asked for, as sent but in lower case; empty for the default
     */
    record Info(java.util.Set<String> sections) implements Command {
        public Info {
            sections = java.util.Set.copyOf(sections);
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
