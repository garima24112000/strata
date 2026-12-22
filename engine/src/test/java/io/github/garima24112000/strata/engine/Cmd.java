package io.github.garima24112000.strata.engine;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Short names for commands and results in tests. Strings are UTF-8. */
final class Cmd {
    private Cmd() {
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static Key key(String s) {
        return Key.of(bytes(s));
    }

    static Command set(String key, String value) {
        return new Command.Set(key(key), bytes(value));
    }

    static Command setPx(String key, String value, long ms) {
        return new Command.Set(key(key), bytes(value), Command.Condition.ALWAYS, ms, Command.TimeUnit.MILLISECONDS);
    }

    static Command setEx(String key, String value, long seconds) {
        return new Command.Set(key(key), bytes(value), Command.Condition.ALWAYS, seconds, Command.TimeUnit.SECONDS);
    }

    /** SET with a condition and an optional time (ms; 0 for none). */
    static Command set(String key, String value, Command.Condition condition, long ms) {
        return new Command.Set(key(key), bytes(value), condition, ms, Command.TimeUnit.MILLISECONDS);
    }

    static Command expire(String key, long seconds) {
        return new Command.Expire(key(key), seconds, Command.TimeUnit.SECONDS);
    }

    static Command pexpire(String key, long ms) {
        return new Command.Expire(key(key), ms, Command.TimeUnit.MILLISECONDS);
    }

    static Command ttl(String key) {
        return new Command.Ttl(key(key), Command.TimeUnit.SECONDS);
    }

    static Command pttl(String key) {
        return new Command.Ttl(key(key), Command.TimeUnit.MILLISECONDS);
    }

    static Command persist(String key) {
        return new Command.Persist(key(key));
    }

    static Result invalidExpire(String command) {
        return new Result.Err("ERR invalid expire time in '" + command + "' command");
    }

    static Command get(String key) {
        return new Command.Get(key(key));
    }

    static Command del(String... keys) {
        return new Command.Del(Arrays.stream(keys).map(Cmd::key).toList());
    }

    static Command exists(String... keys) {
        return new Command.Exists(Arrays.stream(keys).map(Cmd::key).toList());
    }

    static Command incr(String key) {
        return new Command.Incr(key(key), 1);
    }

    static Command decr(String key) {
        return new Command.Incr(key(key), -1);
    }

    static Command incrby(String key, long by) {
        return new Command.Incr(key(key), by);
    }

    static Command lpush(String key, String... elements) {
        return new Command.Push(key(key), true, elements(elements));
    }

    static Command rpush(String key, String... elements) {
        return new Command.Push(key(key), false, elements(elements));
    }

    static Command lpop(String key) {
        return new Command.Pop(key(key), true, Command.Pop.NO_COUNT);
    }

    static Command rpop(String key) {
        return new Command.Pop(key(key), false, Command.Pop.NO_COUNT);
    }

    static Command lpop(String key, long count) {
        return new Command.Pop(key(key), true, count);
    }

    static Command rpop(String key, long count) {
        return new Command.Pop(key(key), false, count);
    }

    static Command lrange(String key, long start, long stop) {
        return new Command.ListRange(key(key), start, stop);
    }

    static Command llen(String key) {
        return new Command.ListLength(key(key));
    }

    /** {@code HSET key f1 v1 f2 v2 ...}: alternating fields and values. */
    static Command hset(String key, String... fieldsAndValues) {
        if (fieldsAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("fields and values alternate: " + Arrays.toString(fieldsAndValues));
        }
        Key[] fields = new Key[fieldsAndValues.length / 2];
        byte[][] values = new byte[fields.length][];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = key(fieldsAndValues[2 * i]);
            values[i] = bytes(fieldsAndValues[2 * i + 1]);
        }
        return new Command.HashSet(key(key), fields, values);
    }

    static Command hget(String key, String field) {
        return new Command.HashGet(key(key), key(field));
    }

    static Command hdel(String key, String... fields) {
        return new Command.HashDelete(key(key), Arrays.stream(fields).map(Cmd::key).toList());
    }

    static Command hgetall(String key) {
        return new Command.HashGetAll(key(key));
    }

    static Command hlen(String key) {
        return new Command.HashLength(key(key));
    }

    /**
     * {@code HGETALL}'s reply as text, sorted by field, because its order is not defined (ADR-010,
     * section 5). A field that appears twice is an error, not merged.
     */
    static java.util.SortedMap<String, String> pairs(Result result) {
        byte[][] all = ((Result.Array) result).values();
        java.util.SortedMap<String, String> pairs = new java.util.TreeMap<>();
        for (int i = 0; i < all.length; i += 2) {
            if (pairs.put(text(all[i]), text(all[i + 1])) != null) {
                throw new AssertionError("field " + text(all[i]) + " appears twice");
            }
        }
        return pairs;
    }

    static byte[][] elements(String... values) {
        return Arrays.stream(values).map(Cmd::bytes).toArray(byte[][]::new);
    }

    static Result wrongType() {
        return new Result.Err("WRONGTYPE Operation against a key holding the wrong kind of value");
    }

    static Command mget(String... keys) {
        return new Command.Mget(Arrays.stream(keys).map(Cmd::key).toList());
    }

    /** {@code MSET k1 v1 k2 v2 ...}: alternating keys and values. */
    static Command mset(String... keysAndValues) {
        if (keysAndValues.length == 0 || keysAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("keys and values alternate: " + Arrays.toString(keysAndValues));
        }
        List<Command.Mset.Pair> pairs = new java.util.ArrayList<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            pairs.add(new Command.Mset.Pair(key(keysAndValues[i]), bytes(keysAndValues[i + 1])));
        }
        return new Command.Mset(pairs);
    }

    /** An array reply; a null string is a nil element. */
    static Result array(String... values) {
        byte[][] elements = new byte[values.length][];
        for (int i = 0; i < values.length; i++) {
            elements[i] = values[i] == null ? null : bytes(values[i]);
        }
        return new Result.Array(elements);
    }

    static Result notAnInteger() {
        return new Result.Err("ERR value is not an integer or out of range");
    }

    static Result overflow() {
        return new Result.Err("ERR increment or decrement would overflow");
    }

    static Command ping() {
        return new Command.Ping(null);
    }

    static Command echo(String message) {
        return new Command.Echo(bytes(message));
    }

    static Command dbsize() {
        return new Command.DbSize();
    }

    static Command quit() {
        return new Command.Quit();
    }

    static Result bulk(String value) {
        return new Result.Bulk(bytes(value));
    }

    static Result integer(long n) {
        return new Result.Int(n);
    }

    static Result uncertainWrite(long f) {
        return new Result.Err("UNCERTAIN persistence failed at seq " + f + "; the outcome of this write is unknown");
    }

    static Result uncertainDependent(long f) {
        return new Result.Err("UNCERTAIN persistence failed at seq " + f + "; this reply depended on a write at or after it");
    }

    static Result readOnly(long f) {
        return new Result.Err("READONLY persistence failed at seq " + f + "; no writes are accepted until restart");
    }

    static List<Result> results(List<Reply> replies) {
        return replies.stream().map(Reply::result).toList();
    }

    static String text(byte[] value) {
        return value == null ? null : new String(value, StandardCharsets.UTF_8);
    }
}
