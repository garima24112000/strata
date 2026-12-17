package io.github.garima24112000.strata.protocol;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * An interactive parser for manual testing; test code only, never in the production jar.
 * Run: {@code ./gradlew -q --console=plain :protocol:playground}
 *
 * <p>Each line typed is one network piece, fed to one {@link RespParser}. Escapes: {@code \r},
 * {@code \n}, {@code \0}, {@code \t}, {@code \\} and {@code \xHH}. An empty line is an empty piece.
 * Lines starting with {@code %} are commands: {@code %request}, {@code %reply}, {@code %reset},
 * {@code %help}, {@code %quit}. A piece that must start with {@code %} is written {@code \x25}.
 *
 * <p>After each piece it prints the values completed, the parser's state, the bytes consumed and
 * whether a partial value is waiting; on an error, its kind, offset and the reply a client gets.
 */
public final class ParserPlayground {
    private final PrintStream out;
    private boolean request = true;
    private RespParser parser;
    private int pieces;

    ParserPlayground(PrintStream out) {
        this.out = out;
        reset();
    }

    public static void main(String[] args) throws IOException {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        ParserPlayground playground = new ParserPlayground(out);
        out.println("RESP2 parser playground. One line = one network piece; escapes \\r \\n \\0 \\t \\\\ \\xHH.");
        out.println("Commands: %request, %reply, %reset, %help, %quit.");
        playground.printMode();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.ISO_8859_1));
        String line;
        while ((line = in.readLine()) != null) {
            if (!playground.handle(line)) {
                break;
            }
        }
    }

    /** Handles one typed line; returns false to quit. */
    boolean handle(String line) {
        if (line.startsWith("%")) {
            return command(line.substring(1).trim());
        }
        byte[] piece;
        try {
            piece = unescape(line);
        } catch (IllegalArgumentException e) {
            out.println("  not sent: " + e.getMessage());
            return true;
        }
        feed(piece);
        return true;
    }

    private boolean command(String name) {
        switch (name) {
            case "request" -> {
                request = true;
                reset();
                printMode();
            }
            case "reply" -> {
                request = false;
                reset();
                printMode();
            }
            case "reset" -> {
                reset();
                printMode();
            }
            case "help" -> out.println("  %request or %reply: switch mode (and reset); %reset: new parser; %quit: leave."
                    + " Escapes: \\r \\n \\0 \\t \\\\ \\xHH. An empty line is an empty piece.");
            case "quit", "exit" -> {
                return false;
            }
            default -> out.println("  unknown command %" + name + " (try %help)");
        }
        return true;
    }

    private void reset() {
        parser = request ? RespParser.forRequests(RespLimits.defaults()) : RespParser.forReplies(RespLimits.defaults());
        pieces = 0;
    }

    private void printMode() {
        out.println("Mode " + (request ? "REQUEST" : "REPLY") + ", default limits, new parser.");
    }

    private void feed(byte[] piece) {
        pieces++;
        out.println("piece " + pieces + ": " + piece.length + " bytes '" + ErrorText.escape(piece, 200) + "'");
        ByteBuffer buf = ByteBuffer.wrap(piece);
        int values = 0;
        try {
            RespValue v;
            while ((v = parser.next(buf)) != null) {
                values++;
                out.println("  value: " + show(v));
            }
        } catch (RespProtocolException e) {
            out.println("  error: " + e.kind() + " at offset " + e.offset() + " (" + e.reason() + ")");
            out.println("  reply: " + ErrorText.escape(RespEncoder.encode(e.toReply()), 200));
            out.println("  consumed: " + buf.position() + " of " + piece.length + " bytes of this piece"
                    + " (the bad byte is not consumed), " + parser.offset() + " in total");
            out.println("  the connection would now close; %reset for a new parser");
            return;
        } catch (IllegalStateException e) {
            out.println("  refused: the parser already failed; %reset for a new parser");
            return;
        }
        if (values == 0) {
            out.println("  value: (none completed)");
        }
        RespParser.Snapshot s = parser.snapshot();
        out.println("  state: " + state(s));
        out.println("  consumed: " + buf.position() + " of " + piece.length + " bytes of this piece, "
                + parser.offset() + " in total");
        out.println("  partial value waiting: " + (parser.hasPartialValue() ? "yes" : "no"));
    }

    private static String state(RespParser.Snapshot s) {
        StringBuilder b = new StringBuilder(s.state().toString());
        switch (s.state()) {
            case NUM, NUM_LF -> b.append(" (number so far ").append(s.number()).append(", ").append(s.digits()).append(" digits)");
            case BULK, BULK_CR, BULK_LF -> b.append(" (payload ").append(s.payloadFilled()).append(" of ")
                    .append(s.payloadDeclared()).append(" bytes)");
            default -> {
            }
        }
        List<Integer> wants = s.frameWants();
        if (!wants.isEmpty()) {
            b.append("; open arrays (outermost first):");
            for (int i = 0; i < wants.size(); i++) {
                b.append(' ').append(s.frameSizes().get(i)).append(" of ").append(wants.get(i));
            }
        }
        return b.toString();
    }

    /** A value in one line: bulk "SET", simple "OK", error "ERR x", integer 42, array [...], null bulk, null array. */
    static String show(RespValue v) {
        return switch (v) {
            case SimpleString s -> "simple \"" + ErrorText.escape(s.toByteArray(), 200) + "\"";
            case ErrorValue e -> "error \"" + ErrorText.escape(e.toByteArray(), 200) + "\"";
            case IntegerValue i -> "integer " + i.value();
            case BulkString s -> "bulk \"" + ErrorText.escape(s.toByteArray(), 200) + "\"";
            case NullBulkString n -> "null bulk";
            case NullArray n -> "null array";
            case ArrayValue a -> {
                StringBuilder b = new StringBuilder("array(" + a.size() + ") [");
                for (int i = 0; i < a.size(); i++) {
                    b.append(i == 0 ? "" : ", ").append(show(a.elements().get(i)));
                }
                yield b.append(']').toString();
            }
        };
    }

    /** Turns the typed text into bytes: \r \n \0 \t \\ \xHH; every other character is one byte (Latin-1). */
    static byte[] unescape(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c > 0xFF) {
                throw new IllegalArgumentException("character U+" + String.format("%04X", (int) c)
                        + " is not one byte; use \\xHH");
            }
            if (c != '\\') {
                out.write(c);
                continue;
            }
            if (i + 1 >= text.length()) {
                throw new IllegalArgumentException("a \\ at the end of the line; write \\\\ for a backslash");
            }
            char e = text.charAt(++i);
            switch (e) {
                case 'r' -> out.write('\r');
                case 'n' -> out.write('\n');
                case '0' -> out.write(0);
                case 't' -> out.write('\t');
                case '\\' -> out.write('\\');
                case 'x' -> {
                    String hex = text.substring(i + 1, Math.min(text.length(), i + 3));
                    if (hex.length() != 2 || !hex.matches("[0-9a-fA-F]{2}")) {
                        throw new IllegalArgumentException("\\x needs two hex digits, got '" + hex + "'");
                    }
                    out.write(Integer.parseInt(hex, 16));
                    i += 2;
                }
                default -> throw new IllegalArgumentException("unknown escape \\" + e
                        + " (use \\r \\n \\0 \\t \\\\ \\xHH)");
            }
        }
        return out.toByteArray();
    }
}
