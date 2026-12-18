package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.RespValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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

    /** SET options of Redis that Strata will support later (Day 4); any other option is a syntax error. */
    private static final List<String> LATER_SET_OPTIONS = List.of("EX", "PX", "EXAT", "PXAT", "NX", "XX", "KEEPTTL", "GET");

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
        if (is(name, "PING")) {
            return n == 0 ? new Command.Ping(null) : n == 1 ? new Command.Ping(args.get(1)) : arity("ping");
        }
        if (is(name, "ECHO")) {
            return n == 1 ? new Command.Echo(args.get(1)) : arity("echo");
        }
        if (is(name, "GET")) {
            return n == 1 ? new Command.Get(Key.of(args.get(1))) : arity("get");
        }
        if (is(name, "SET")) {
            if (n < 2) {
                return arity("set");
            }
            if (n > 2) {
                return setOption(args.get(3));
            }
            return new Command.Set(Key.of(args.get(1)), args.get(2));
        }
        if (is(name, "DEL")) {
            return n >= 1 ? new Command.Del(keys(args)) : arity("del");
        }
        if (is(name, "EXISTS")) {
            return n >= 1 ? new Command.Exists(keys(args)) : arity("exists");
        }
        if (is(name, "QUIT")) {
            return new Command.Quit(); // Redis ignores QUIT's arguments
        }
        return unknown(name, args);
    }

    private static List<Key> keys(List<byte[]> args) {
        List<Key> keys = new ArrayList<>(args.size() - 1);
        for (int i = 1; i < args.size(); i++) {
            keys.add(Key.of(args.get(i)));
        }
        return keys;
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

    private static Command arity(String name) {
        return new Command.Reject("ERR wrong number of arguments for '" + name + "' command", false);
    }

    private static Command setOption(byte[] option) {
        for (String later : LATER_SET_OPTIONS) {
            if (is(option, later)) {
                return new Command.Reject("ERR SET option " + later + " is not supported yet; only SET key value is", false);
            }
        }
        return new Command.Reject("ERR syntax error", false);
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
