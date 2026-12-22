package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.RespEncoder;
import io.github.garima24112000.strata.protocol.RespValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** CommandCodec and ReplyCodec without sockets. */
@Tag("layer-independent")
@net.jqwik.api.Tag("layer-independent") // jqwik reads its own tag; starts no server, or tests virtual threads only: runs once, in :server:test
class CodecTest {
    /** The fixed charges as numbers (ADR-010, section 2). */
    private static final long WRITE = 832;
    private static final long KEY = 384;
    private static final long ELEMENT = 48;
    private static final long FIELD = 192;


    private static Command decode(String... args) {
        List<RespValue> parts = new ArrayList<>();
        for (String a : args) {
            parts.add(BulkString.ofAscii(a));
        }
        return CommandCodec.decode(ArrayValue.of(parts));
    }

    @Test
    void namesAreCaseInsensitiveAndWritesAreWriteClass() {
        assertInstanceOf(Command.Ping.class, decode("pInG"));
        assertInstanceOf(Command.Set.class, decode("set", "k", "v"));
        assertTrue(decode("SET", "k", "v").writeClass());
        assertTrue(decode("del", "k").writeClass());
        assertTrue(!decode("GET", "k").writeClass());
        assertInstanceOf(Command.Quit.class, decode("quit", "ignored"));
        assertTrue(!CommandCodec.is("GÉT".getBytes(StandardCharsets.ISO_8859_1), "GET"));
    }

    @Test
    void countersAndMgetDecode() {
        assertEquals(new Command.Incr(io.github.garima24112000.strata.engine.Key.of("k".getBytes()), 1), decode("incr", "k"));
        assertEquals(new Command.Incr(io.github.garima24112000.strata.engine.Key.of("k".getBytes()), -1), decode("DECR", "k"));
        assertEquals(new Command.Incr(io.github.garima24112000.strata.engine.Key.of("k".getBytes()), Long.MIN_VALUE),
                decode("INCRBY", "k", "-9223372036854775808"));
        assertTrue(decode("INCR", "k").writeClass());
        assertTrue(!decode("MGET", "a", "b", "a").writeClass());
        assertEquals(3, ((Command.Mget) decode("MGET", "a", "b", "a")).keys().size());
        assertEquals(new Command.Reject("ERR value is not an integer or out of range", false), decode("INCRBY", "k", "+1"));
        assertEquals(new Command.Reject("ERR unknown command 'DECRBY', with args beginning with: 'k' '1' ", false),
                decode("DECRBY", "k", "1"));
    }

    @Test
    void listCommandsDecode() {
        Command.Push push = (Command.Push) decode("lpush", "l", "a", "b");
        assertTrue(push.left() && push.writeClass());
        assertEquals(2, push.elements().length);
        assertTrue(!((Command.Push) decode("RPUSH", "l", "a")).left());
        io.github.garima24112000.strata.engine.Key l = io.github.garima24112000.strata.engine.Key.of("l".getBytes());
        assertEquals(new Command.Pop(l, true, Command.Pop.NO_COUNT), decode("LPOP", "l"));
        assertEquals(new Command.Pop(l, false, 0), decode("rpop", "l", "0"));
        assertTrue(decode("LPOP", "l").writeClass());
        assertEquals(new Command.ListRange(l, Long.MIN_VALUE, -1), decode("LRANGE", "l", "-9223372036854775808", "-1"));
        assertTrue(!decode("LRANGE", "l", "0", "1").writeClass());
        assertEquals(new Command.ListLength(l), decode("LLEN", "l"));
    }

    /** ADR-010, section 6: what a push, a pop and an expiry change of a list can stage. */
    @Test
    void listWriteCreditCoversWhatCanBeStaged() {
        assertEquals(WRITE + KEY + 1 + 41 + 2 * ELEMENT + 3, CommandCodec.writeCredit(decode("RPUSH", "l", "a", "bc"), 7));
        assertEquals(WRITE + KEY + 1 + 33, CommandCodec.writeCredit(decode("LPOP", "l", "1000"), 7));
        assertEquals(WRITE + KEY + 1 + 33, CommandCodec.writeCredit(decode("PERSIST", "l"), 10));
        assertEquals(WRITE + KEY + 1 + 33, CommandCodec.writeCredit(decode("EXPIRE", "l", "9"), 10));
        assertEquals(5_000, CommandCodec.writeCredit(decode("RPUSH", "l", "a"), 5_000));
    }

    /** compat.sh's comparison of HGETALL: the order of pairs is ignored, and nothing else is. */
    @Test
    void compatComparesHgetallAsPairs() {
        java.util.function.Function<String, String> sorted = s -> new String(CompatCompare.withSortedPairs(
                s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)), java.nio.charset.StandardCharsets.ISO_8859_1);
        String ab = ":2\r\n*4\r\n$1\r\na\r\n$2\r\n\r\n\r\n$1\r\nb\r\n$0\r\n\r\n+OK\r\n$-1\r\n*0\r\n";
        String ba = ":2\r\n*4\r\n$1\r\nb\r\n$0\r\n\r\n$1\r\na\r\n$2\r\n\r\n\r\n+OK\r\n$-1\r\n*0\r\n";
        String swapped = ":2\r\n*4\r\n$1\r\nb\r\n$2\r\n\r\n\r\n$1\r\na\r\n$0\r\n\r\n+OK\r\n$-1\r\n*0\r\n";
        assertEquals(sorted.apply(ab), sorted.apply(ba));
        assertEquals(ab, sorted.apply(ab));
        assertTrue(!sorted.apply(ab).equals(sorted.apply(swapped)), "values under the wrong fields");
    }

    @Test
    void hashCommandsDecode() {
        io.github.garima24112000.strata.engine.Key h = io.github.garima24112000.strata.engine.Key.of("h".getBytes());
        io.github.garima24112000.strata.engine.Key f = io.github.garima24112000.strata.engine.Key.of("f".getBytes());
        Command.HashSet set = (Command.HashSet) decode("hset", "h", "f", "1", "f", "2");
        assertTrue(set.writeClass());
        assertEquals(List.of(f, f), List.of(set.fields()), "a repeated field is the executor's business");
        assertEquals("2", new String(set.values()[1]));
        assertEquals(new Command.HashGet(h, f), decode("HGET", "h", "f"));
        assertEquals(new Command.HashDelete(h, List.of(f, f)), decode("hDel", "h", "f", "f"));
        assertTrue(decode("HDEL", "h", "f").writeClass());
        assertEquals(new Command.HashGetAll(h), decode("HGETALL", "h"));
        assertEquals(new Command.HashLength(h), decode("HLEN", "h"));
        assertTrue(!decode("HGETALL", "h").writeClass());
        assertEquals(new Command.DbSize(), decode("dbsize"));
        assertEquals(new Command.Reject("ERR wrong number of arguments for 'dbsize' command", false), decode("DBSIZE", "x"));
        assertEquals(new Command.Info(java.util.Set.of()), decode("INFO"));
        assertEquals(new Command.Info(java.util.Set.of("stats", "keyspace")), decode("info", "Stats", "KEYSPACE", "stats"));
        Command wrong = new Command.Reject("ERR wrong number of arguments for 'hset' command", false);
        assertEquals(wrong, decode("HSET", "h", "f"));
        assertEquals(wrong, decode("HSET", "h", "f", "1", "g"));
    }

    /** ADR-010, sections 2 and 6: what HSET and HDEL can stage. */
    @Test
    void hashWriteCreditCoversWhatCanBeStaged() {
        assertEquals(WRITE + KEY + 1 + 25 + 2 * FIELD + 6, CommandCodec.writeCredit(decode("HSET", "h", "a", "bc", "d", "ef"), 7));
        assertEquals(WRITE + KEY + 1 + 25 + 2 * FIELD + 3, CommandCodec.writeCredit(decode("HDEL", "h", "a", "bc"), 7));
        assertEquals(5_000, CommandCodec.writeCredit(decode("HSET", "h", "a", "b"), 5_000));
    }

    /** ADR-009, section 6: a counter's write credit covers its widest result and a kept expiry. */
    @Test
    void aCountersWriteCreditCoversWhatItCanStage() {
        Command incr = decode("INCR", "k");
        assertEquals(WRITE + KEY + 1 + 20 + 8, CommandCodec.writeCredit(incr, 7));
        assertEquals(5_000, CommandCodec.writeCredit(incr, 5_000));
    }

    /**
     * ADR-009, section 7a: an array's counted output is its whole encoded length, as a long: a
     * million nils count 5 bytes each, not 0, and 40 references to one 64 MiB value count about
     * 2.5 GiB (no copy is made to find that out).
     */
    @Test
    void anArrayCountsItsWholeEncodedLengthAsALong() {
        Result.Array nils = new Result.Array(new byte[1_000_000][]);
        assertEquals("*1000000\r\n".length() + 5L * 1_000_000, ReplyCodec.payloadLength(nils));
        byte[] big = new byte[64 << 20];
        byte[][] same = new byte[40][];
        java.util.Arrays.fill(same, big);
        long one = ("$" + big.length + "\r\n").length() + (long) big.length + 2;
        assertEquals("*40\r\n".length() + 40 * one, ReplyCodec.payloadLength(new Result.Array(same)));
        assertTrue(ReplyCodec.payloadLength(new Result.Array(same)) > Integer.MAX_VALUE);
    }

    /**
     * ADR-009, section 7a: an array reply written through the cursor, into buffers of any size and
     * with any large-value threshold (the large values written apart, as the threads writer does),
     * is byte for byte the protocol encoder's encoding, and its length is encodedLength.
     */
    @Property(tries = 2_000)
    void anArrayStreamedInPiecesIsTheProtocolEncoding(
            @ForAll @Size(max = 30) List<@net.jqwik.api.constraints.WithNull(0.2) @Size(max = 300) byte[]> elements,
            @ForAll @net.jqwik.api.constraints.IntRange(min = 1, max = 700) int bufferSize,
            @ForAll @net.jqwik.api.constraints.IntRange(min = 0, max = 400) int largeBody) {
        Result.Array array = new Result.Array(elements.toArray(byte[][]::new));
        byte[] want = RespEncoder.encode(ReplyCodec.toResp(array));
        assertEquals(want.length, ReplyCodec.encodedLength(array));
        assertEquals(want.length, ReplyCodec.payloadLength(array), "an array counts its encoded length");
        java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(bufferSize);
        ReplyCodec.Cursor cursor = new ReplyCodec.Cursor(array);
        int rounds = 0;
        while (true) {
            boolean done = cursor.copyInto(buffer, largeBody);
            got.write(buffer.array(), 0, buffer.position());
            buffer.clear();
            if (done) {
                break;
            }
            byte[] body = cursor.largeBodyNext(largeBody);
            if (body != null) {
                assertTrue(body.length > largeBody);
                got.writeBytes(body);
            }
            assertTrue(++rounds < 1_000_000, "the cursor makes progress");
        }
        assertTrue(cursor.done());
        assertArrayEquals(want, got.toByteArray());
        assertArrayEquals(want, ReplyCodec.encode(array));
    }

    @Test
    void replyEncodingMatchesTheProtocolEncoder() {
        List<Result> results = List.of(Result.OK, Result.PONG, Result.NIL, new Result.Int(-42), new Result.Err("ERR x"),
                new Result.Bulk("a\r\nb".getBytes(StandardCharsets.ISO_8859_1)), new Result.Bulk(new byte[20_000]));
        for (Result r : results) {
            assertArrayEquals(RespEncoder.encode(ReplyCodec.toResp(r)), ReplyCodec.encode(r), r.toString());
            assertEquals(ReplyCodec.encode(r).length, ReplyCodec.encodedLength(r));
        }
        assertEquals(2, ReplyCodec.payloadLength(Result.OK));
        assertEquals(3, ReplyCodec.payloadLength(new Result.Int(-42)));
        assertEquals(0, ReplyCodec.payloadLength(Result.NIL));
    }

    /** Any request becomes a command or a reject whose text is a valid error reply. */
    @Property(tries = 2_000)
    void anyRequestDecodesWithoutThrowingAndErrorsArePrintable(@ForAll @Size(min = 1, max = 6) List<byte[]> args) {
        List<RespValue> parts = new ArrayList<>();
        for (byte[] a : args) {
            parts.add(BulkString.of(a));
        }
        Command c = CommandCodec.decode(ArrayValue.of(parts));
        if (c instanceof Command.Reject r) {
            ErrorText.error(r.error()); // throws unless printable ASCII
            assertEquals(ReplyCodec.encode(new Result.Err(r.error())).length,
                    RespEncoder.encode(ErrorText.error(r.error())).length);
        }
    }
}
