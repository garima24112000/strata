package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.StrictInteger;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.RespValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * A parsed request to an engine {@link Command} (ADR-002, section 2): the name resolved
 * case-insensitively, the number of arguments checked, arguments as byte arrays the engine then
 * owns. A request that cannot become a command becomes {@link Command.Reject}, whose error reply
 * keeps its place among the connection's replies. Client bytes enter error text only through
 * {@link ErrorText#show}.
 */
public final class CommandCodec {
    /**
     * Arguments are added to an unknown command's error while the list is shorter than this many
     * characters: Redis's loop (checked against redis-server 8.12.2 by scripts/compat.sh). Each
     * argument goes through {@link ErrorText#show}, so unlike Redis it is escaped and cut at 32 bytes.
     */
    static final int SHOWN_ARGUMENT_CHARS = 128;

    static final String NOT_AN_INTEGER = "ERR value is not an integer or out of range";

    static final String NOT_POSITIVE = "ERR value is out of range, must be positive";

    /**
     * Every command Strata knows. {@link #decode} switches over it without a default, so a command cannot
     * be known here and not decoded, or the reverse; CompatibilityMatrixTest compares it with the
     * table in docs/compatibility.md.
     */
    enum Name {
        PING, ECHO, GET, SET, EXPIRE, PEXPIRE, TTL, PTTL, PERSIST, DEL, EXISTS, INCR, DECR, INCRBY, MGET,
        MSET, LPUSH, RPUSH, LPOP, RPOP, LRANGE, LLEN, HSET, HGET, HDEL, HGETALL, HLEN, DBSIZE, INFO, QUIT;

        private static final Name[] ALL = values();

        /** The command a client named, in any case, or null. */
        static Name of(byte[] name) {
            for (Name known : ALL) {
                if (is(name, known.name())) {
                    return known;
                }
            }
            return null;
        }
    }

    private CommandCodec() {
    }

    /**
     * The command for one request from {@code RespParser.forRequests}: an array of one or more bulk
     * strings (the parser guarantees that shape, for inline commands too).
     */
    public static Command decode(RespValue request) {
        if (!(request instanceof ArrayValue array) || array.size() == 0) {
            throw new IllegalArgumentException("not a request: " + request);
        }
        List<byte[]> args = new ArrayList<>(array.size());
        for (RespValue element : array.elements()) {
            if (!(element instanceof BulkString bulk)) {
                throw new IllegalArgumentException("request element is not a bulk string: " + element);
            }
            args.add(bulk.toByteArray());
        }
        byte[] name = args.get(0);
        int n = args.size() - 1;
        Name known = Name.of(name);
        if (known == null) {
            return unknown(name, args);
        }
        return switch (known) {
            case PING -> n == 0 ? new Command.Ping(null) : n == 1 ? new Command.Ping(args.get(1)) : arity("ping");
            case ECHO -> n == 1 ? new Command.Echo(args.get(1)) : arity("echo");
            case GET -> n == 1 ? new Command.Get(Key.of(args.get(1))) : arity("get");
            case SET -> n < 2 ? arity("set") : set(args);
            case EXPIRE -> n < 2 ? arity("expire") : expire(args, "EXPIRE", Command.TimeUnit.SECONDS);
            case PEXPIRE -> n < 2 ? arity("pexpire") : expire(args, "PEXPIRE", Command.TimeUnit.MILLISECONDS);
            case TTL -> n == 1 ? new Command.Ttl(Key.of(args.get(1)), Command.TimeUnit.SECONDS) : arity("ttl");
            case PTTL -> n == 1 ? new Command.Ttl(Key.of(args.get(1)), Command.TimeUnit.MILLISECONDS) : arity("pttl");
            case PERSIST -> n == 1 ? new Command.Persist(Key.of(args.get(1))) : arity("persist");
            case DEL -> n >= 1 ? new Command.Del(keys(args)) : arity("del");
            case EXISTS -> n >= 1 ? new Command.Exists(keys(args)) : arity("exists");
            case INCR -> n == 1 ? new Command.Incr(Key.of(args.get(1)), 1) : arity("incr");
            case DECR -> n == 1 ? new Command.Incr(Key.of(args.get(1)), -1) : arity("decr");
            case INCRBY -> {
                if (n != 2) {
                    yield arity("incrby");
                }
                // The increment is checked before the stored value, as in Redis (ADR-009, section 6).
                yield StrictInteger.isValid(args.get(2))
                        ? new Command.Incr(Key.of(args.get(1)), StrictInteger.parse(args.get(2)))
                        : new Command.Reject(NOT_AN_INTEGER, false);
            }
            case MGET -> n >= 1 ? new Command.Mget(keys(args)) : arity("mget");
            case MSET -> n >= 2 && n % 2 == 0 ? new Command.Mset(pairs(args)) : arity("mset");
            case LPUSH -> n >= 2 ? push(args, true) : arity("lpush");
            case RPUSH -> n >= 2 ? push(args, false) : arity("rpush");
            case LPOP -> n == 1 || n == 2 ? pop(args, true) : arity("lpop");
            case RPOP -> n == 1 || n == 2 ? pop(args, false) : arity("rpop");
            case LRANGE -> {
                if (n != 3) {
                    yield arity("lrange");
                }
                // Both integers are checked before the key is looked at, as in Redis (ADR-010, section 5).
                yield StrictInteger.isValid(args.get(2)) && StrictInteger.isValid(args.get(3))
                        ? new Command.ListRange(Key.of(args.get(1)), StrictInteger.parse(args.get(2)), StrictInteger.parse(args.get(3)))
                        : new Command.Reject(NOT_AN_INTEGER, false);
            }
            case LLEN -> n == 1 ? new Command.ListLength(Key.of(args.get(1))) : arity("llen");
            case HSET -> n >= 3 && n % 2 == 1 ? hashSet(args) : arity("hset");
            case HGET -> n == 2 ? new Command.HashGet(Key.of(args.get(1)), Key.of(args.get(2))) : arity("hget");
            case HDEL -> n >= 2 ? new Command.HashDelete(Key.of(args.get(1)), keys(args.subList(1, args.size()))) : arity("hdel");
            case HGETALL -> n == 1 ? new Command.HashGetAll(Key.of(args.get(1))) : arity("hgetall");
            case HLEN -> n == 1 ? new Command.HashLength(Key.of(args.get(1))) : arity("hlen");
            case DBSIZE -> n == 0 ? new Command.DbSize() : arity("dbsize");
            case INFO -> new Command.Info(args.subList(1, args.size()).stream().map(CommandCodec::lowerCase)
                    .collect(Collectors.toSet()));
            case QUIT -> new Command.Quit(); // Redis ignores QUIT's arguments
        };
    }

    private static Command push(List<byte[]> args, boolean left) {
        return new Command.Push(Key.of(args.get(1)), left, args.subList(2, args.size()).toArray(byte[][]::new));
    }

    /** {@code LPOP key [count]}: the count is checked before the key is looked at, as in Redis. */
    private static Command pop(List<byte[]> args, boolean left) {
        long count = Command.Pop.NO_COUNT;
        if (args.size() == 3) {
            byte[] arg = args.get(2);
            if (!StrictInteger.isValid(arg) || StrictInteger.parse(arg) < 0) {
                return new Command.Reject(NOT_POSITIVE, false);
            }
            count = StrictInteger.parse(arg);
        }
        return new Command.Pop(Key.of(args.get(1)), left, count);
    }

    /** {@code HSET}'s arguments, a repeated field included: the executor keeps its last value. */
    private static Command hashSet(List<byte[]> args) {
        Key[] fields = new Key[(args.size() - 2) / 2];
        byte[][] values = new byte[fields.length][];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = Key.of(args.get(2 + 2 * i));
            values[i] = args.get(3 + 2 * i);
        }
        return new Command.HashSet(Key.of(args.get(1)), fields, values);
    }

    /** Every argument after the first: keys, or a hash's field names. */
    private static List<Key> keys(List<byte[]> args) {
        List<Key> keys = new ArrayList<>(args.size() - 1);
        for (int i = 1; i < args.size(); i++) {
            keys.add(Key.of(args.get(i)));
        }
        return keys;
    }

    /** {@code MSET}'s arguments as pairs, a repeated key included: the executor keeps its last value. */
    private static List<Command.Mset.Pair> pairs(List<byte[]> args) {
        List<Command.Mset.Pair> pairs = new ArrayList<>((args.size() - 1) / 2);
        for (int i = 1; i < args.size(); i += 2) {
            pairs.add(new Command.Mset.Pair(Key.of(args.get(i)), args.get(i + 1)));
        }
        return pairs;
    }

    /** ASCII case-insensitive comparison with a known name, without decoding the client's bytes. */
    static boolean is(byte[] name, String known) {
        if (name.length != known.length()) {
            return false;
        }
        for (int i = 0; i < name.length; i++) {
            int b = name[i];
            if (b >= 'a' && b <= 'z') {
                b -= 'a' - 'A';
            }
            if (b != known.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** A section name of {@code INFO}: ASCII letters in lower case, one character per byte. */
    private static String lowerCase(byte[] arg) {
        return new String(arg, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
    }

    private static Command arity(String name) {
        return new Command.Reject("ERR wrong number of arguments for '" + name + "' command", false);
    }

    /**
     * {@code SET key value [NX | XX] [EX s | PX ms]} (ADR-009, section 5), checked in Redis's order:
     * every option is scanned for syntax first (Redis's grammar, including the options Strata does
     * not support), then Strata's unsupported options, then the number, then its sign. Overflow with
     * the executor's time is checked at execution.
     */
    private static Command set(List<byte[]> args) {
        boolean nx = false;
        boolean xx = false;
        boolean keepTtl = false;
        String expiryKind = null; // EX, PX, EXAT or PXAT
        byte[] expiryArg = null;
        byte[] unsupported = null;
        for (int i = 3; i < args.size(); i++) {
            byte[] option = args.get(i);
            boolean hasNext = i + 1 < args.size();
            if (is(option, "NX") && !xx) {
                nx = true;
            } else if (is(option, "XX") && !nx) {
                xx = true;
            } else if (is(option, "GET")) {
                unsupported = unsupported == null ? option : unsupported;
            } else if (is(option, "KEEPTTL") && expiryKind == null) {
                keepTtl = true;
                unsupported = unsupported == null ? option : unsupported;
            } else if (expiryOption(option) != null && !keepTtl && hasNext
                    && (expiryKind == null || expiryKind.equals(expiryOption(option)))) {
                expiryKind = expiryOption(option); // the same option again: the last one wins
                if (expiryKind.endsWith("AT")) {
                    unsupported = unsupported == null ? option : unsupported;
                }
                expiryArg = args.get(++i);
            } else {
                return new Command.Reject("ERR syntax error", false);
            }
        }
        if (unsupported != null) {
            return new Command.Reject("ERR SET option " + ErrorText.showBare(unsupported) + " is not supported", false);
        }
        Command.Condition condition = nx ? Command.Condition.NX : xx ? Command.Condition.XX : Command.Condition.ALWAYS;
        long ttl = 0;
        Command.TimeUnit unit = Command.TimeUnit.MILLISECONDS;
        if (expiryKind != null) {
            if (!StrictInteger.isValid(expiryArg)) {
                return new Command.Reject(NOT_AN_INTEGER, false);
            }
            ttl = StrictInteger.parse(expiryArg);
            if (ttl <= 0) {
                return new Command.Reject("ERR invalid expire time in 'set' command", false);
            }
            unit = expiryKind.equals("EX") ? Command.TimeUnit.SECONDS : Command.TimeUnit.MILLISECONDS;
        }
        return new Command.Set(Key.of(args.get(1)), args.get(2), condition, ttl, unit);
    }

    private static String expiryOption(byte[] option) {
        for (String kind : List.of("EX", "PX", "EXAT", "PXAT")) {
            if (is(option, kind)) {
                return kind;
            }
        }
        return null;
    }

    /**
     * {@code EXPIRE key seconds} / {@code PEXPIRE key ms} (ADR-009, section 5): options first (an
     * unknown one is Redis's error; {@code NX}, {@code XX}, {@code GT}, {@code LT} are refused as not
     * supported), then the integer. Range checks need the executor's time.
     */
    private static Command expire(List<byte[]> args, String name, Command.TimeUnit unit) {
        byte[] unsupported = null;
        for (int i = 3; i < args.size(); i++) {
            byte[] option = args.get(i);
            if (is(option, "NX") || is(option, "XX") || is(option, "GT") || is(option, "LT")) {
                unsupported = unsupported == null ? option : unsupported;
            } else {
                return new Command.Reject("ERR Unsupported option " + ErrorText.showBare(option), false);
            }
        }
        if (unsupported != null) {
            return new Command.Reject("ERR " + name + " option " + ErrorText.showBare(unsupported) + " is not supported", false);
        }
        if (!StrictInteger.isValid(args.get(2))) {
            return new Command.Reject(NOT_AN_INTEGER, false);
        }
        return new Command.Expire(Key.of(args.get(1)), StrictInteger.parse(args.get(2)), unit);
    }

    /**
     * The pending-write credit a write-class command takes (ADR-009, section 6; ADR-002, section 4):
     * the larger of its request bytes and the most it can stage, so what it stages never exceeds
     * what it took, and the surplus is returned at execution.
     */
    static long writeCredit(Command command, long requestBytes) {
        return Math.max(requestBytes, command.mostStagedBytes());
    }

    private static Command unknown(byte[] name, List<byte[]> args) {
        StringBuilder text = new StringBuilder("ERR unknown command ").append(ErrorText.show(name));
        if (args.size() > 1) { // Redis omits the list when there are no arguments
            StringBuilder shown = new StringBuilder();
            for (int i = 1; i < args.size() && shown.length() < SHOWN_ARGUMENT_CHARS; i++) {
                shown.append(ErrorText.show(args.get(i))).append(' ');
            }
            text.append(", with args beginning with: ").append(shown);
        }
        return new Command.Reject(text.toString(), false);
    }

    /** For logs and tests: the command's name in upper case, or "?" for a reject. */
    static String nameOf(Command command) {
        return command instanceof Command.Reject ? "?" : command.getClass().getSimpleName().toUpperCase(Locale.ROOT);
    }

    static String ascii(byte[] bytes) {
        return new String(bytes, StandardCharsets.US_ASCII);
    }
}
