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

    static Command get(String key) {
        return new Command.Get(key(key));
    }

    static Command del(String... keys) {
        return new Command.Del(Arrays.stream(keys).map(Cmd::key).toList());
    }

    static Command exists(String... keys) {
        return new Command.Exists(Arrays.stream(keys).map(Cmd::key).toList());
    }

    static Command ping() {
        return new Command.Ping(null);
    }

    static Command echo(String message) {
        return new Command.Echo(bytes(message));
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
