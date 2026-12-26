package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.server.History.End;
import io.github.garima24112000.strata.server.History.Entry;
import io.github.garima24112000.strata.server.History.How;
import io.github.garima24112000.strata.server.History.Outcome;
import io.github.garima24112000.strata.server.History.Start;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Tag;

/** What is written to a history file is read back unchanged, whatever bytes it holds. */
@Tag("layer-independent")
class HistoryFileProperties {

    @Property(tries = 2_000)
    void aHistoryIsReadBackAsItWasWritten(@ForAll long seed) throws IOException {
        Random random = new Random(seed);
        List<Start> starts = new ArrayList<>();
        for (int i = random.nextInt(4); i > 0; i--) {
            List<Entry> entries = new ArrayList<>();
            for (int n = random.nextInt(12); n > 0; n--) {
                entries.add(entry(random));
            }
            long failed = random.nextInt(3) == 0 ? 1 + number(random) : 0;
            starts.add(new Start(pick(random, Persistence.Durability.values()), number(random), number(random), entries,
                    new End(pick(random, How.values()), number(random), failed, failed != 0 && random.nextBoolean(), number(random),
                            random.nextBoolean() ? 0 : number(random))));
        }
        History history = new History(starts);
        String text = HistoryFile.text(history);
        assertTrue(text.chars().allMatch(c -> c == '\n' || c == '\t' || c >= ' ' && c < 0x7f), "plain text only");
        same(history, HistoryFile.parse(text));
    }

    /** Compared field by field: a mistake in the text alone would otherwise be made twice and not be seen. */
    private static void same(History written, History read) {
        assertEquals(written.starts().size(), read.starts().size());
        for (int i = 0; i < written.starts().size(); i++) {
            Start w = written.starts().get(i);
            Start r = read.starts().get(i);
            assertEquals(List.of(w.level(), w.limit(), w.fromSeq(), w.end()), List.of(r.level(), r.limit(), r.fromSeq(), r.end()));
            assertEquals(w.entries().size(), r.entries().size());
            for (int k = 0; k < w.entries().size(); k++) {
                Entry a = w.entries().get(k);
                Entry b = r.entries().get(k);
                assertArrayEquals(a.args().toArray(), b.args().toArray());
                assertEquals(a.reply(), b.reply());
                assertEquals(new Entry(a.client(), a.index(), List.of(), a.outcome(), a.seq(), a.position(), a.time(), a.sent(), a.received(), null),
                        new Entry(b.client(), b.index(), List.of(), b.outcome(), b.seq(), b.position(), b.time(), b.sent(), b.received(), null));
            }
        }
    }

    private static Entry entry(Random random) {
        List<byte[]> args = new ArrayList<>();
        for (int i = 1 + random.nextInt(4); i > 0; i--) {
            args.add(bytes(random));
        }
        return new Entry(random.nextInt(1000), random.nextInt(1000), args, pick(random, Outcome.values()), maybe(random), maybe(random),
                maybe(random), number(random), maybe(random), reply(random));
    }

    private static Result reply(Random random) {
        return switch (random.nextInt(8)) {
            case 0 -> null;
            case 1 -> new Result.Status(new String(bytes(random), StandardCharsets.ISO_8859_1));
            case 2 -> new Result.Err(new String(bytes(random), StandardCharsets.ISO_8859_1));
            case 3 -> new Result.Int(random.nextLong());
            case 4 -> new Result.Bulk(bytes(random));
            case 5 -> Result.NIL;
            case 6 -> Result.NIL_ARRAY;
            default -> {
                byte[][] values = new byte[random.nextInt(4)][];
                for (int i = 0; i < values.length; i++) {
                    values[i] = random.nextInt(3) == 0 ? null : bytes(random);
                }
                yield new Result.Array(values);
            }
        };
    }

    /** Often the bytes that mean something in the format, and often padding. */
    private static byte[] bytes(Random random) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(6); i > 0; i--) {
            text.append(switch (random.nextInt(5)) {
                case 0 -> "x".repeat(random.nextInt(40));
                case 1 -> pick(random, "%", "~", " ", "\t", "\n", "{", "}", "%{3}", "*2", "$", "-", "?", "\r");
                case 2 -> String.valueOf((char) random.nextInt(256));
                default -> random.nextInt(100) + "." + random.nextInt(100);
            });
        }
        return text.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static long number(Random random) {
        return random.nextInt(4) == 0 ? random.nextLong(Long.MAX_VALUE) : random.nextInt(50);
    }

    private static long maybe(Random random) {
        return random.nextInt(4) == 0 ? Entry.UNKNOWN : number(random);
    }

    @SafeVarargs
    private static <T> T pick(Random random, T... values) {
        return values[random.nextInt(values.length)];
    }

    @Example
    void anExample() throws IOException {
        Entry set = new Entry(3, 17, List.of("SET".getBytes(StandardCharsets.US_ASCII), "k 1".getBytes(StandardCharsets.US_ASCII),
                ("3.17" + "x".repeat(1800)).getBytes(StandardCharsets.US_ASCII)), Outcome.OK, 41, 41, 1_766_600_000_123L, 8_123_456, 8_354_460,
                Result.OK);
        String text = HistoryFile.text(new History(List.of(new Start(Persistence.Durability.ALWAYS, 100, 0, List.of(set), End.STOPPED))));
        assertEquals(HistoryFile.FIRST_LINE + """

                start 1\talways\tB 100\tfrom-seq 0
                1\t3\t17\tOK\t41\t41\t1766600000123\t8123456\t8354460\tSET k%201 3.17%{1800}\t+OK
                end 1\tstop\tcommitted 0\tfailed-from -\tlost-bytes 0
                """, text);
    }

    @Example
    void whatIsNotAHistoryIsRefused() {
        for (String text : List.of("", "strata-history 2\n", HistoryFile.FIRST_LINE + "\n1\t2\t3\n",
                HistoryFile.FIRST_LINE + "\nstart 1\talways\tB 100\tfrom-seq 0\n",
                HistoryFile.FIRST_LINE + "\nstart 1\talways\tB x\tfrom-seq 0\nend 1\tstop\tcommitted 0\tfailed-from -\tlost-bytes 0\n",
                HistoryFile.FIRST_LINE + "\nstart 2\talways\tB 100\tfrom-seq 0\n")) {
            assertThrows(IOException.class, () -> HistoryFile.parse(text), text);
        }
    }
}
