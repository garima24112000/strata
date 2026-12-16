package io.github.garima24112000.strata.protocol;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.Tuple;

/**
 * Generators for the protocol properties (ADR-008, step 1.3). They aim at the edges on purpose:
 * all 256 byte values and CR/LF inside payloads, empty strings and arrays, nulls, nesting up to and
 * past the depth limit, the integers 0, ±1, Long.MIN_VALUE and Long.MAX_VALUE, inline commands
 * (including POST and Host: as first word), skipped requests, mutated streams, small limits, and
 * cuts that make empty and one-byte pieces. Properties record statistics and fail if an edge is
 * never reached.
 */
final class RespArbitraries {
    /** jqwik's default list sizes lean heavily towards the minimum; stream-level lists use this instead. */
    static final RandomDistribution UNIFORM = RandomDistribution.uniform();

    private RespArbitraries() {
    }

    // ---- bytes

    /** Bytes the grammar cares about, mixed in more often than chance would. */
    static final byte[] INTERESTING = TestSupport.bytes("\r\n$*:+-0129 \t\"'\0PpOSTHh:x");

    static Arbitrary<Byte> interestingByte() {
        byte[] extra = {(byte) 0xFF, (byte) 0x80, 0x0B, 0x7F};
        byte[] all = TestSupport.concat(INTERESTING, extra);
        List<Byte> boxed = new ArrayList<>();
        for (byte b : all) {
            boxed.add(b);
        }
        return Arbitraries.frequencyOf(
                Tuple.of(3, Arbitraries.of(boxed)),
                Tuple.of(2, Arbitraries.bytes()));
    }

    /** Payload bytes: mostly mixed, sometimes all 256 values shuffled, sometimes empty. */
    static Arbitrary<byte[]> payload(int maxLength) {
        List<Byte> all256 = new ArrayList<>();
        for (int i = 0; i < 256; i++) {
            all256.add((byte) i);
        }
        return Arbitraries.frequencyOf(
                Tuple.of(8, interestingByte().array(byte[].class).ofMaxSize(maxLength)),
                Tuple.of(1, Arbitraries.shuffle(all256).map(RespArbitraries::unbox)),
                Tuple.of(1, Arbitraries.just(new byte[0])));
    }

    /** Line text: any bytes but CR and LF. */
    static Arbitrary<byte[]> lineText(int maxLength) {
        return interestingByte().filter(b -> b != '\r' && b != '\n').array(byte[].class).ofMaxSize(maxLength);
    }

    static final long[] EDGE_INTEGERS = {0, 1, -1, 9, 10, -10, Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE + 1,
        Long.MAX_VALUE - 1, Integer.MAX_VALUE, Integer.MIN_VALUE};

    static Arbitrary<Long> integers() {
        Long[] edges = Arrays.stream(EDGE_INTEGERS).boxed().toArray(Long[]::new);
        return Arbitraries.frequencyOf(
                Tuple.of(2, Arbitraries.of(edges)),
                Tuple.of(2, Arbitraries.longs()),
                Tuple.of(2, Arbitraries.longs().between(-1000, 1000)));
    }

    // ---- RESP values (REPLY mode)

    static Arbitrary<RespValue> leaf() {
        return Arbitraries.frequencyOf(
                Tuple.of(2, lineText(12).map(SimpleString::of)),
                Tuple.of(1, lineText(12).map(ErrorValue::of)),
                Tuple.of(3, integers().map(IntegerValue::new)),
                Tuple.of(4, payload(24).map(BulkString::of)),
                Tuple.of(1, Arbitraries.just(NullBulkString.INSTANCE)),
                Tuple.of(1, Arbitraries.just(NullArray.INSTANCE)),
                Tuple.of(1, Arbitraries.just(ArrayValue.of())));
    }

    /*
     * Nested values are built from flat jqwik combinations (lists of leaves plus a list of
     * operations or a depth) and folded into arrays. Recursive arbitraries are much slower here:
     * jqwik looks generators up by an arbitrary's structural hash, so deep arbitrary trees are
     * re-hashed on every try.
     */

    /** An array of up to 12 leaves, with nested arrays opened and closed by {@code ops}, at most 4 deep. */
    static Arbitrary<RespValue> tree() {
        return Combinators.combine(leaf().list().ofMaxSize(12), Arbitraries.integers().between(0, 9).list().ofMaxSize(12))
                .as(RespArbitraries::nest);
    }

    static ArrayValue nest(List<RespValue> leaves, List<Integer> ops) {
        ArrayDeque<List<RespValue>> open = new ArrayDeque<>();
        open.push(new ArrayList<>());
        for (int i = 0; i < leaves.size(); i++) {
            int op = i < ops.size() ? ops.get(i) : 0;
            if (op >= 8 && open.size() < 4) {
                open.push(new ArrayList<>());
            } else if (op == 7 && open.size() > 1) {
                List<RespValue> done = open.pop();
                open.peek().add(ArrayValue.of(done));
            }
            open.peek().add(leaves.get(i));
        }
        while (open.size() > 1) {
            List<RespValue> done = open.pop();
            open.peek().add(ArrayValue.of(done));
        }
        return ArrayValue.of(open.pop());
    }

    /**
     * A chain of 1 to {@code maxDepth} nested arrays around one leaf, some levels with a neighbour.
     * Its depth (counting every '*', see {@link #depth}) never exceeds {@code maxDepth}.
     */
    static Arbitrary<RespValue> spine(int maxDepth) {
        return Combinators.combine(Arbitraries.integers().between(1, maxDepth), leaf().list().ofMaxSize(4), leaf())
                .as((d, side, core) -> {
                    RespValue v = chain(d, side, core);
                    // a leaf that is itself an array ('*0', '*-1') adds one level
                    return depth(v) <= maxDepth ? v : chain(d - 1, side, core);
                });
    }

    private static RespValue chain(int levels, List<RespValue> side, RespValue core) {
        RespValue v = core;
        for (int level = 0; level < levels; level++) {
            List<RespValue> items = new ArrayList<>();
            if (level < side.size()) {
                items.add(side.get(level));
            }
            items.add(v);
            v = ArrayValue.of(items);
        }
        return v;
    }

    /** Any value at most {@code maxDepth} deep: leaves, small trees, and long chains. */
    static Arbitrary<RespValue> value(int maxDepth) {
        return Arbitraries.frequencyOf(
                Tuple.of(4, leaf()),
                Tuple.of(6, tree()),
                Tuple.of(1, spine(maxDepth)));
    }

    /**
     * How many '*' headers deep a value goes, the way the parser's depth limit counts: an array,
     * empty or null, is one level more than its elements; any other value is 0. Iterative.
     */
    static int depth(RespValue v) {
        int max = 0;
        ArrayList<RespValue> level = new ArrayList<>(List.of(v));
        for (int d = 0; !level.isEmpty(); d++) {
            ArrayList<RespValue> next = new ArrayList<>();
            for (RespValue x : level) {
                if (x instanceof ArrayValue || x instanceof NullArray) {
                    max = d + 1;
                }
                if (x instanceof ArrayValue a) {
                    next.addAll(a.elements());
                }
            }
            level = next;
        }
        return max;
    }

    // ---- requests (REQUEST mode)

    /** One request item: its wire bytes and the value the server should get (null if skipped). */
    record Item(byte[] wire, RespValue expected) {
        @Override
        public String toString() {
            return ErrorText.escape(wire, 200);
        }
    }

    static Item reply(RespValue v) {
        return new Item(RespEncoder.encode(v), v);
    }

    static Arbitrary<Item> arrayCommand() {
        return payload(12).map(BulkString::of).list().ofMinSize(1).ofMaxSize(5)
                .map(words -> reply(ArrayValue.of(words)));
    }

    /** A word an inline line can carry: no space, tab, CR, LF, NUL or quote. Other bytes are fine. */
    static Arbitrary<byte[]> inlineWord() {
        return interestingByte()
                .filter(b -> b != ' ' && b != '\t' && b != '\r' && b != '\n' && b != 0 && b != '"' && b != '\'')
                .array(byte[].class).ofMinSize(1).ofMaxSize(8);
    }

    /** Near misses for the cross-protocol check, which ignores case: none of these is POST or Host:. */
    private static final String[] FIRST_WORDS = {"GET", "PING", "SET", "host", "Host", "Hosts:", "POSTS", "pos"};
    private static final String[] CROSS_PROTOCOL_WORDS = {"POST", "post", "PoSt", "Host:", "HOST:", "host:"};

    /**
     * An inline command: words separated by runs of spaces and tabs, optional leading and trailing
     * separators, ending in CRLF or a bare LF. With {@code crossProtocol}, the first word is
     * sometimes POST or Host: (then the item expects nothing: the parser must fail).
     */
    static Arbitrary<Item> inlineCommand(boolean crossProtocol) {
        // The first word must not start with '*' unless separators come before it: a request that
        // starts with '*' is an array, not an inline line (ADR-008 section 5).
        Arbitrary<byte[]> first = crossProtocol
                ? Arbitraries.frequencyOf(
                        Tuple.of(6, inlineWord()),
                        Tuple.of(2, Arbitraries.of(FIRST_WORDS).map(TestSupport::bytes)),
                        Tuple.of(1, Arbitraries.of(CROSS_PROTOCOL_WORDS).map(TestSupport::bytes)))
                : Arbitraries.frequencyOf(
                        Tuple.of(6, inlineWord().filter(w -> !isCrossProtocolWord(w) && w[0] != '*')),
                        Tuple.of(2, Arbitraries.of(FIRST_WORDS).map(TestSupport::bytes)));
        Arbitrary<String> separator = Arbitraries.strings().withChars(' ', '\t').ofMinLength(1).ofMaxLength(3);
        Arbitrary<String> edge = Arbitraries.strings().withChars(' ', '\t').ofMaxLength(2);
        return Combinators.combine(first, inlineWord().list().ofMaxSize(3), separator.list().ofSize(3), edge, edge,
                Arbitraries.of("\r\n", "\n"))
                .as((w0, rest, seps, lead, trail, end) -> {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    List<RespValue> words = new ArrayList<>();
                    out.writeBytes(TestSupport.bytes(lead));
                    out.writeBytes(w0);
                    words.add(BulkString.of(w0));
                    for (int i = 0; i < rest.size(); i++) {
                        out.writeBytes(TestSupport.bytes(seps.get(i)));
                        out.writeBytes(rest.get(i));
                        words.add(BulkString.of(rest.get(i)));
                    }
                    out.writeBytes(TestSupport.bytes(trail + end));
                    return new Item(out.toByteArray(), isCrossProtocolWord(w0) ? null : ArrayValue.of(words));
                });
    }

    static boolean isCrossProtocolWord(byte[] w) {
        String s = new String(w, java.nio.charset.StandardCharsets.ISO_8859_1);
        return s.equalsIgnoreCase("POST") || s.equalsIgnoreCase("HOST:");
    }

    /** Requests a server skips without a reply: *0, *-1, blank lines. */
    static Arbitrary<Item> skipped() {
        return Arbitraries.of("*0\r\n", "*-1\r\n", "\r\n", "\n", " \t \r\n", "\t\n")
                .map(s -> new Item(TestSupport.bytes(s), null));
    }

    static Arbitrary<Item> requestItem(boolean crossProtocol) {
        return Arbitraries.frequencyOf(
                Tuple.of(5, arrayCommand()),
                Tuple.of(4, inlineCommand(crossProtocol)),
                Tuple.of(1, skipped()));
    }

    // ---- streams for the comparison with the reference parser

    /** How the stream was made; recorded as a statistic. */
    enum Source {
        REPLY_VALUES,
        REQUEST_ITEMS,
        REPLY_VALUES_AS_REQUESTS,
        NOISE,
    }

    /** A mode, limits, and a stream: valid, mutated or noise. */
    record Stream(boolean request, RespLimits limits, boolean smallLimits, Source source, int mutations, byte[] input) {
        @Override
        public String toString() {
            return (request ? "REQUEST" : "REPLY") + (smallLimits ? " " + limits : " defaults") + " " + source
                    + " mutations=" + mutations + " input='" + ErrorText.escape(input, 10_000) + "' (" + input.length
                    + " bytes)";
        }
    }

    /** Each limit is tight one time in four (so that limit can be the first one broken), else its default. */
    static Arbitrary<RespLimits> smallLimits() {
        RespLimits d = RespLimits.defaults();
        return Combinators.combine(
                tightOr(Arbitraries.integers().between(0, 16), d.maxBulkLength()),
                tightOr(Arbitraries.integers().between(0, 5), d.maxArrayCount()),
                tightOr(Arbitraries.longs().between(1, 200), d.maxValueBytes()),
                tightOr(Arbitraries.integers().between(1, 4), d.maxDepth()),
                tightOr(Arbitraries.integers().between(0, 12), d.maxLineLength()))
                .as(RespLimits::new);
    }

    private static <T> Arbitrary<T> tightOr(Arbitrary<T> tight, T dflt) {
        return Arbitraries.frequencyOf(Tuple.of(1, tight), Tuple.of(3, Arbitraries.just(dflt)));
    }

    static byte[] concat(List<byte[]> parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        parts.forEach(out::writeBytes);
        return out.toByteArray();
    }

    /*
     * Built once: jqwik memoizes generators per arbitrary, so arbitraries are not rebuilt per try.
     * jqwik's own edge cases are off for these stream-level lists: mixed in at several nested
     * levels they made most streams a single value. The generators weight their own edge values.
     */
    private static final Arbitrary<byte[]> REPLY_VALUES =
            // depth up to 34: past the default limit of 32, so TOO_DEEP happens with default limits too
            value(34).map(RespEncoder::encode).list().ofMinSize(1).ofMaxSize(5).withSizeDistribution(UNIFORM)
                    .withoutEdgeCases().map(RespArbitraries::concat);
    private static final Arbitrary<byte[]> REQUEST_ITEMS =
            requestItem(true).map(Item::wire).list().ofMinSize(1).ofMaxSize(5).withSizeDistribution(UNIFORM)
                    .withoutEdgeCases().map(RespArbitraries::concat);
    private static final Arbitrary<byte[]> NOISE =
            interestingByte().array(byte[].class).ofMinSize(1).ofMaxSize(40).withSizeDistribution(UNIFORM);

    private record Base(Source source, byte[] bytes) {
    }

    /** One change to a valid stream: replace, insert or delete a byte, or truncate. */
    record Mutation(int kind, double where, byte b) {
        byte[] apply(byte[] in) {
            int at = (int) (where * in.length);
            switch (kind) {
                case 0: { // replace
                    if (in.length == 0) {
                        return in;
                    }
                    byte[] out = in.clone();
                    out[Math.min(at, in.length - 1)] = b;
                    return out;
                }
                case 1: { // insert
                    byte[] out = new byte[in.length + 1];
                    System.arraycopy(in, 0, out, 0, at);
                    out[at] = b;
                    System.arraycopy(in, at, out, at + 1, in.length - at);
                    return out;
                }
                case 2: { // delete
                    if (in.length == 0) {
                        return in;
                    }
                    int d = Math.min(at, in.length - 1);
                    byte[] out = new byte[in.length - 1];
                    System.arraycopy(in, 0, out, 0, d);
                    System.arraycopy(in, d + 1, out, d, in.length - d - 1);
                    return out;
                }
                default: // truncate
                    return Arrays.copyOf(in, at);
            }
        }
    }

    static Arbitrary<Mutation> mutation() {
        return Combinators.combine(
                Arbitraries.frequencyOf(Tuple.of(4, Arbitraries.just(0)), Tuple.of(3, Arbitraries.just(1)),
                        Tuple.of(2, Arbitraries.just(2)), Tuple.of(1, Arbitraries.just(3))),
                Arbitraries.doubles().between(0, 1).withSpecialValue(0.0),
                interestingByte())
                .as(Mutation::new);
    }

    /** Streams in both modes, with default or small limits, valid, mutated (1 to 3 changes) or noise. */
    static Arbitrary<Stream> streams() {
        Arbitrary<Base> replyBase = Arbitraries.frequencyOf(
                Tuple.of(9, REPLY_VALUES.map(b -> new Base(Source.REPLY_VALUES, b))),
                Tuple.of(1, NOISE.map(b -> new Base(Source.NOISE, b))));
        Arbitrary<Base> requestBase = Arbitraries.frequencyOf(
                Tuple.of(8, REQUEST_ITEMS.map(b -> new Base(Source.REQUEST_ITEMS, b))),
                Tuple.of(1, REPLY_VALUES.map(b -> new Base(Source.REPLY_VALUES_AS_REQUESTS, b))),
                Tuple.of(1, NOISE.map(b -> new Base(Source.NOISE, b))));
        Arbitrary<Boolean> small = Arbitraries.frequencyOf(
                Tuple.of(3, Arbitraries.just(true)), Tuple.of(2, Arbitraries.just(false)));
        Arbitrary<List<Mutation>> mutations = Arbitraries.frequencyOf(
                Tuple.of(1, Arbitraries.just(List.of())),
                Tuple.of(1, mutation().list().ofMinSize(1).ofMaxSize(3)));
        Arbitrary<Stream> replies = Combinators.combine(small, smallLimits(), replyBase, mutations)
                .as((isSmall, limits, base, muts) -> stream(false, isSmall, limits, base, muts));
        Arbitrary<Stream> requests = Combinators.combine(small, smallLimits(), requestBase, mutations)
                .as((isSmall, limits, base, muts) -> stream(true, isSmall, limits, base, muts));
        // jqwik's edge cases are off here too: otherwise they all come from the noise branch and
        // crowd out the weights above.
        return Arbitraries.oneOf(replies, requests).withoutEdgeCases();
    }

    private static Stream stream(boolean request, boolean isSmall, RespLimits small, Base base, List<Mutation> mutations) {
        byte[] in = base.bytes();
        List<Mutation> applied = base.source() == Source.NOISE ? List.of() : mutations;
        for (Mutation m : applied) {
            in = m.apply(in);
        }
        return new Stream(request, isSmall ? small : RespLimits.defaults(), isSmall, base.source(), applied.size(), in);
    }

    // ---- cuts

    /**
     * Where to cut an input, independent of its length, so cases combine without flatMap:
     * {@code whole}, {@code one byte per piece}, {@code random} (a few cuts at the given fractions of
     * the length; equal cuts make empty pieces) or {@code dense} (each position cut with chance 1/2,
     * from {@code seed}).
     */
    record Cuts(String how, List<Double> fractions, long seed) {
        int[] at(int n) {
            switch (how) {
                case "whole":
                    return new int[0];
                case "one byte per piece": {
                    int[] each = new int[Math.max(0, n - 1)];
                    for (int i = 0; i < each.length; i++) {
                        each[i] = i + 1;
                    }
                    return each;
                }
                case "random":
                    return fractions.stream().mapToInt(f -> (int) Math.min(n, Math.floor(f * (n + 1)))).sorted().toArray();
                default: {
                    java.util.Random r = new java.util.Random(seed);
                    return java.util.stream.IntStream.rangeClosed(0, n).filter(i -> r.nextBoolean()).toArray();
                }
            }
        }

        List<byte[]> pieces(byte[] in) {
            List<byte[]> out = new ArrayList<>();
            int from = 0;
            for (int c : at(in.length)) {
                out.add(Arrays.copyOfRange(in, from, c));
                from = c;
            }
            out.add(Arrays.copyOfRange(in, from, in.length));
            return out;
        }

        @Override
        public String toString() {
            return switch (how) {
                case "random" -> "random " + fractions;
                case "dense" -> "dense seed=" + seed;
                default -> how;
            };
        }
    }

    static Arbitrary<Cuts> cuts() {
        Arbitrary<Double> fraction = Arbitraries.doubles().between(0, 1).withSpecialValue(0.0).withSpecialValue(1.0);
        return Arbitraries.frequencyOf(
                Tuple.of(1, Arbitraries.just(new Cuts("whole", List.of(), 0))),
                Tuple.of(2, Arbitraries.just(new Cuts("one byte per piece", List.of(), 0))),
                Tuple.of(4, fraction.list().ofMinSize(1).ofMaxSize(6).map(f -> new Cuts("random", f, 0))),
                Tuple.of(3, Arbitraries.longs().map(seed -> new Cuts("dense", List.of(), seed))));
    }

    static byte[] unbox(List<Byte> list) {
        byte[] out = new byte[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
