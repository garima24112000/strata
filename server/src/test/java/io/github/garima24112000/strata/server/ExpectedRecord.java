package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Effect;
import io.github.garima24112000.strata.engine.Expiry;
import io.github.garima24112000.strata.engine.HashHeader;
import io.github.garima24112000.strata.engine.Key;
import io.github.garima24112000.strata.engine.ListHeader;
import io.github.garima24112000.strata.server.HistoryChecker.KeyState;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The log record that a command must have made (ADR-004, sections 1 and 10). It is worked out from the command a client sent and the
 * checker's own states before and after it, never by the server's code. Only where a list or a hash lies (its generation and
 * indexes), which no client sees, is taken from the records before this one.
 */
final class ExpectedRecord {
    /** The list or hash each key held after the records so far. */
    private final Map<Key, Object> headers = new HashMap<>();

    /** Takes the next record of the log. */
    void passed(List<Effect> record) {
        for (Effect effect : record) {
            switch (effect) {
                case Effect.Put p -> headers.remove(p.key());
                case Effect.Delete d -> headers.remove(d.key());
                case Effect.Expire x -> { }
                case Effect.ListWrite w -> headers.put(w.key(), w.header());
                case Effect.HashWrite w -> headers.put(w.key(), w.header());
            }
        }
    }

    /** Null if {@code record} is exactly what {@code write} makes; else what is wrong. */
    String difference(List<Effect> record, Op write, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        String found = text(record);
        String expected;
        try {
            expected = text(of(write, before, after));
        } catch (IllegalStateException e) {
            expected = e.getMessage();
        }
        return found.equals(expected) ? null : write + ": the log's record is " + found + ", and must be " + expected;
    }

    private List<Effect> of(Op w, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        return switch (w.command()) {
            case Command.Set s -> List.of(put(s.key(), after));
            case Command.Incr c -> List.of(put(c.key(), after));
            case Command.Mset m -> m.pairs().stream().map(Command.Mset.Pair::key).distinct().map(k -> put(k, after)).toList();
            case Command.Del d -> d.keys().stream().distinct().filter(k -> live(k, before, w.time()) != null)
                    .map(k -> (Effect) new Effect.Delete(k)).toList();
            case Command.Expire x -> List.of(expiry(x.key(), after));
            case Command.Persist p -> List.of(expiry(p.key(), after));
            case Command.Push p -> List.of(push(p, w, before, after));
            case Command.Pop p -> List.of(pop(p, before, after));
            case Command.HashSet s -> List.of(hashSet(s, w, before, after));
            case Command.HashDelete d -> List.of(hashDelete(d, before, after));
            default -> throw new IllegalArgumentException("not a write: " + w);
        };
    }

    private static KeyState live(Key key, Map<Key, KeyState> state, long time) {
        KeyState e = state.get(key);
        return e != null && Expiry.live(e.at(), time) ? e : null;
    }

    private static Effect put(Key key, Map<Key, KeyState> after) {
        return new Effect.Put(key, after.get(key).value(), after.get(key).at());
    }

    /** {@code EXPIRE} and {@code PERSIST}: only the expiry; an expiry that is not later than the write deletes the key. */
    private Effect expiry(Key key, Map<Key, KeyState> after) {
        KeyState now = after.get(key);
        if (now == null) {
            return new Effect.Delete(key);
        }
        if (now.list() != null) {
            ListHeader old = header(key, ListHeader.class);
            return new Effect.ListWrite(key, new ListHeader(old.generation(), old.head(), old.tail(), now.at()));
        }
        if (now.hash() != null) {
            HashHeader old = header(key, HashHeader.class);
            return new Effect.HashWrite(key, new HashHeader(old.generation(), old.count(), now.at()));
        }
        return new Effect.Expire(key, now.at());
    }

    private Effect push(Command.Push p, Op w, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        KeyState now = after.get(p.key());
        ListHeader old = live(p.key(), before, w.time()) == null ? null : header(p.key(), ListHeader.class);
        int n = p.elements().length;
        int size = now.list().size();
        long head = (old == null ? 0 : old.head()) - (p.left() ? n : 0);
        long tail = (old == null ? 0 : old.tail()) + (p.left() ? 0 : n);
        List<byte[]> pushed = p.left() ? now.list().subList(0, n) : now.list().subList(size - n, size);
        return new Effect.ListWrite(p.key(), new ListHeader(old == null ? w.seq() : old.generation(), head, tail, now.at()),
                p.left() ? head : tail - n, pushed.toArray(byte[][]::new));
    }

    private Effect pop(Command.Pop p, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        KeyState now = after.get(p.key());
        if (now == null) {
            return new Effect.Delete(p.key());
        }
        ListHeader old = header(p.key(), ListHeader.class);
        int n = before.get(p.key()).list().size() - now.list().size();
        return new Effect.ListWrite(p.key(), new ListHeader(old.generation(), old.head() + (p.left() ? n : 0),
                old.tail() - (p.left() ? 0 : n), now.at()));
    }

    private Effect hashSet(Command.HashSet s, Op w, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        KeyState now = after.get(s.key());
        long generation = live(s.key(), before, w.time()) == null ? w.seq() : header(s.key(), HashHeader.class).generation();
        Key[] fields = new LinkedHashSet<>(List.of(s.fields())).toArray(Key[]::new);
        byte[][] values = new byte[fields.length][];
        for (int i = 0; i < fields.length; i++) {
            values[i] = now.hash().get(fields[i]);
        }
        return new Effect.HashWrite(s.key(), new HashHeader(generation, now.hash().size(), now.at()), fields, values, new Key[0]);
    }

    private Effect hashDelete(Command.HashDelete d, Map<Key, KeyState> before, Map<Key, KeyState> after) {
        KeyState now = after.get(d.key());
        if (now == null) {
            return new Effect.Delete(d.key());
        }
        Set<Key> removed = new HashSet<>(d.fields());
        removed.retainAll(before.get(d.key()).hash().keySet());
        return new Effect.HashWrite(d.key(), new HashHeader(header(d.key(), HashHeader.class).generation(), now.hash().size(), now.at()),
                new Key[0], new byte[0][], removed.toArray(Key[]::new));
    }

    private <T> T header(Key key, Class<T> type) {
        Object header = headers.get(key);
        if (!type.isInstance(header)) {
            throw new IllegalStateException("a change of a " + type.getSimpleName() + " that the log does not have");
        }
        return type.cast(header);
    }

    // ---- as text: two effects are the same exactly if their texts are

    /** The order of the effects, and of the fields in one, means nothing: each key and field is there once. */
    static String text(List<Effect> effects) {
        return effects.stream().map(ExpectedRecord::text).sorted().toList().toString();
    }

    private static String text(Effect effect) {
        return switch (effect) {
            case Effect.Put p -> "put " + name(p.key()) + " " + HistoryFile.escape(p.value()) + at(p.at());
            case Effect.Delete d -> "delete " + name(d.key());
            case Effect.Expire x -> "expire " + name(x.key()) + at(x.at());
            case Effect.ListWrite w -> "list " + name(w.key()) + " of " + w.header().generation() + " [" + w.header().head() + ", "
                    + w.header().tail() + ")" + at(w.header().at()) + (w.elements().length == 0 ? "" : " with " + List.of(w.elements())
                            .stream().map(HistoryFile::escape).toList() + " from " + w.first());
            case Effect.HashWrite w -> {
                List<String> changes = new ArrayList<>();
                for (int i = 0; i < w.fields().length; i++) {
                    changes.add("set " + name(w.fields()[i]) + " " + HistoryFile.escape(w.values()[i]));
                }
                for (Key field : w.removed()) {
                    changes.add("remove " + name(field));
                }
                yield "hash " + name(w.key()) + " of " + w.header().generation() + " with " + w.header().count() + " fields"
                        + at(w.header().at()) + " " + changes.stream().sorted().toList();
            }
        };
    }

    private static String name(Key key) {
        return HistoryFile.escape(key.toByteArray());
    }

    private static String at(long at) {
        return at == Expiry.NONE ? " no expiry" : " until " + at;
    }
}
