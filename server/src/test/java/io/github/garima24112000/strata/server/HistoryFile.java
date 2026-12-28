package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.History.End;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.History.How;
import io.github.garima24112000.strata.server.History.Outcome;
import io.github.garima24112000.strata.server.History.Start;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A history as text, one line for each command (ADR-005, section 3). Fields are separated by tabs.
 *
 * <pre>
 * strata-history 1   start client op outcome seq position time sent received command reply
 * start 1   always   B 33554432   from-seq 0
 * 1   3   17   OK         41   41   1766600000123   8123456   8354460   SET k1 3.17%{1800}   +OK
 * 1   3   18   UNCERTAIN  ?    ?    ?               8391177   -         DEL k1               ~
 * end 1   kill   committed 41   failed-from -   lost-bytes 0   tables-through 30
 * </pre>
 *
 * <ul>
 *   <li>{@code tables-through} is left out if there were no tables.
 *   <li>A seq is {@code -} if the command got none, and {@code ?} if nobody knows.
 *   <li>Bytes that are not printable, spaces, {@code %} and {@code ~} are written as {@code %xx}. {@code %{n}} stands for n times
 *       {@code x}, the padding that makes values large.
 *   <li>Replies: {@code +status}, {@code -error}, {@code :integer}, {@code $bulk}, {@code *count element ...}; {@code $~} and
 *       {@code *~} are the two nils, {@code ~} in an array is a nil element, and {@code ~} alone means that nothing was received.
 * </ul>
 */
final class HistoryFile {
    static final String FIRST_LINE = "strata-history 1\tstart\tclient\top\toutcome\tseq\tposition\ttime\tsent\treceived\tcommand\treply";
    private static final byte PADDING = 'x';
    /** A shorter run is easier to read as it is. */
    private static final int LEAST_PADDING = 16;

    private HistoryFile() {
    }

    static void write(History history, Path file) throws IOException {
        Files.writeString(file, text(history), StandardCharsets.US_ASCII);
    }

    static History read(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.US_ASCII));
    }

    // ---- writing

    static String text(History history) {
        StringBuilder out = new StringBuilder(FIRST_LINE).append('\n');
        for (int i = 0; i < history.starts().size(); i++) {
            Start start = history.starts().get(i);
            out.append("start ").append(i + 1).append('\t').append(lower(start.level())).append("\tB ").append(start.limit())
                    .append("\tfrom-seq ").append(start.fromSeq()).append('\n');
            for (Entry entry : start.entries()) {
                line(i + 1, entry, out);
            }
            End end = start.end();
            out.append("end ").append(i + 1).append('\t').append(lower(end.how())).append("\tcommitted ").append(end.committed())
                    .append("\tfailed-from ").append(end.failedFrom() == 0 ? "-" : end.failedFrom() + (end.syncFailed() ? " sync" : " write"))
                    .append("\tlost-bytes ").append(end.lostBytes())
                    .append(end.checkpoint() == 0 ? "" : "\ttables-through " + end.checkpoint()).append('\n');
        }
        return out.toString();
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static void line(int start, Entry entry, StringBuilder out) {
        out.append(start).append('\t').append(entry.client()).append('\t').append(entry.index()).append('\t').append(entry.outcome())
                .append('\t').append(entry.seq() == 0 ? "-" : known(entry.seq())).append('\t').append(known(entry.position())).append('\t')
                .append(known(entry.time())).append('\t').append(entry.sent()).append('\t')
                .append(entry.received() == Entry.UNKNOWN ? "-" : Long.toString(entry.received())).append('\t');
        for (int i = 0; i < entry.args().size(); i++) {
            out.append(i == 0 ? "" : " ");
            escape(entry.args().get(i), false, out);
        }
        reply(entry.reply(), out.append('\t'));
        out.append('\n');
    }

    private static String known(long number) {
        return number == Entry.UNKNOWN ? "?" : Long.toString(number);
    }

    private static void reply(Result reply, StringBuilder out) {
        switch (reply) {
            case null -> out.append('~');
            case Result.Status s -> escape(s.text().getBytes(StandardCharsets.ISO_8859_1), true, out.append('+'));
            case Result.Err e -> escape(e.text().getBytes(StandardCharsets.ISO_8859_1), true, out.append('-'));
            case Result.Int n -> out.append(':').append(n.value());
            case Result.Bulk b -> escape(b.value(), false, out.append('$'));
            case Result.Nil n -> out.append("$~");
            case Result.NilArray n -> out.append("*~");
            case Result.Array a -> {
                out.append('*').append(a.size());
                for (byte[] element : a.values()) {
                    out.append(' ');
                    if (element == null) {
                        out.append('~');
                    } else {
                        escape(element, false, out);
                    }
                }
            }
        }
    }

    /** Bytes as this format writes them; two that differ never look the same. */
    static String escape(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        escape(bytes, false, out);
        return out.toString();
    }

    private static void escape(byte[] bytes, boolean spaces, StringBuilder out) {
        for (int i = 0; i < bytes.length; i++) {
            int run = 0;
            while (i + run < bytes.length && bytes[i + run] == PADDING) {
                run++;
            }
            if (run >= LEAST_PADDING) {
                out.append("%{").append(run).append('}');
                i += run - 1;
            } else if (bytes[i] > ' ' && bytes[i] < 0x7f && bytes[i] != '%' && bytes[i] != '~' || spaces && bytes[i] == ' ') {
                out.append((char) bytes[i]);
            } else {
                out.append('%').append(Character.forDigit(bytes[i] >> 4 & 0xf, 16)).append(Character.forDigit(bytes[i] & 0xf, 16));
            }
        }
    }

    // ---- reading

    static History parse(String text) throws IOException {
        String[] lines = text.split("\n");
        if (!lines[0].equals(FIRST_LINE)) {
            throw new IOException("not a history of version 1: " + lines[0]);
        }
        List<Start> starts = new ArrayList<>();
        String[] head = null;
        List<Entry> entries = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].split("\t", -1);
            int number = starts.size() + 1;
            try {
                if (fields[0].equals("start " + number) && head == null) {
                    head = fields;
                    entries = new ArrayList<>();
                } else if (fields[0].equals("end " + number) && head != null) {
                    starts.add(new Start(Persistence.Durability.valueOf(head[1].toUpperCase(Locale.ROOT)), number(head[2], "B "),
                            number(head[3], "from-seq "), List.copyOf(entries), end(fields)));
                    head = null;
                } else if (fields[0].equals(Integer.toString(number)) && head != null && fields.length == 11) {
                    entries.add(entry(fields));
                } else {
                    throw new IllegalArgumentException("not a line that can stand here");
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                throw new IOException("line " + (i + 1) + " of the history: " + e.getMessage() + ": " + lines[i], e);
            }
        }
        if (head != null) {
            throw new IOException("the history has no end of start " + (starts.size() + 1));
        }
        return new History(starts);
    }

    private static long number(String field, String name) {
        if (!field.startsWith(name)) {
            throw new IllegalArgumentException("'" + name + "' is missing");
        }
        return Long.parseLong(field.substring(name.length()));
    }

    private static End end(String[] fields) {
        String failure = fields[3].substring("failed-from ".length());
        boolean failed = !failure.equals("-");
        return new End(How.valueOf(fields[1].toUpperCase(Locale.ROOT)), number(fields[2], "committed "),
                failed ? Long.parseLong(failure.substring(0, failure.indexOf(' '))) : 0, failure.endsWith(" sync"),
                number(fields[4], "lost-bytes "), fields.length == 5 ? 0 : number(fields[5], "tables-through "));
    }

    private static Entry entry(String[] f) {
        List<byte[]> args = new ArrayList<>();
        for (String arg : f[9].split(" ", -1)) {
            args.add(unescape(arg));
        }
        return new Entry(Integer.parseInt(f[1]), Integer.parseInt(f[2]), args, Outcome.valueOf(f[3]), f[4].equals("-") ? 0 : unknown(f[4]),
                unknown(f[5]), unknown(f[6]), Long.parseLong(f[7]), f[8].equals("-") ? Entry.UNKNOWN : Long.parseLong(f[8]), reply(f[10]));
    }

    private static long unknown(String field) {
        return field.equals("?") ? Entry.UNKNOWN : Long.parseLong(field);
    }

    private static Result reply(String text) {
        String rest = text.substring(1);
        return switch (text.charAt(0)) {
            case '~' -> null;
            case '+' -> new Result.Status(new String(unescape(rest), StandardCharsets.ISO_8859_1));
            case '-' -> new Result.Err(new String(unescape(rest), StandardCharsets.ISO_8859_1));
            case ':' -> new Result.Int(Long.parseLong(rest));
            case '$' -> rest.equals("~") ? Result.NIL : new Result.Bulk(unescape(rest));
            case '*' -> {
                if (rest.equals("~")) {
                    yield Result.NIL_ARRAY;
                }
                String[] parts = rest.split(" ", -1);
                byte[][] values = new byte[Integer.parseInt(parts[0])][];
                if (parts.length != values.length + 1) {
                    throw new IllegalArgumentException("an array of " + values.length + " with " + (parts.length - 1) + " elements");
                }
                for (int i = 0; i < values.length; i++) {
                    values[i] = parts[i + 1].equals("~") ? null : unescape(parts[i + 1]);
                }
                yield new Result.Array(values);
            }
            default -> throw new IllegalArgumentException("not a reply: " + text);
        };
    }

    private static byte[] unescape(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '%') {
                out.write(c);
            } else if (text.charAt(i + 1) == '{') {
                int end = text.indexOf('}', i);
                for (int n = Integer.parseInt(text.substring(i + 2, end)); n > 0; n--) {
                    out.write(PADDING);
                }
                i = end;
            } else {
                out.write(Integer.parseInt(text.substring(i + 1, i + 3), 16));
                i += 2;
            }
        }
        return out.toByteArray();
    }
}
