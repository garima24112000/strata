package io.github.garima24112000.strata.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.protocol.RespArbitraries.Cuts;
import io.github.garima24112000.strata.protocol.RespArbitraries.Item;
import io.github.garima24112000.strata.protocol.RespArbitraries.Stream;
import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import io.github.garima24112000.strata.protocol.ReferenceParser.Role;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;

/**
 * ADR-008's step 1.3 properties. Each runs 10,000 tries (junit-platform.properties) with a new seed
 * every run; a failure prints its seed and the command that replays it ({@link PropertyLimitsHook}).
 * Each try's parser work runs under {@link TryTimeLimit}. Each property records statistics and fails
 * if its generators never reached an edge it is meant to cover.
 */
class RespProperties {
    private static final Predicate<Integer> AT_LEAST_ONCE = n -> n > 0;

    /** Values within the default depth limit; built once (jqwik memoizes generators per arbitrary). */
    private static final Arbitrary<RespValue> VALUE_32 = RespArbitraries.value(RespLimits.defaults().maxDepth());

    private static RespParser parser(boolean request, RespLimits limits) {
        return request ? RespParser.forRequests(limits) : RespParser.forReplies(limits);
    }

    // ---- 1. identity: encode then parse

    record ValueCase(RespValue value, byte[] wire, Cuts cuts) {
        @Override
        public String toString() {
            return "wire='" + ErrorText.escape(wire, 10_000) + "' cuts=" + cuts;
        }
    }

    @Provide
    Arbitrary<ValueCase> valuesWithCuts() {
        return Combinators.combine(VALUE_32, RespArbitraries.cuts())
                .as((v, c) -> new ValueCase(v, RespEncoder.encode(v), c));
    }

    private static final List<String> VALUE_FEATURES = List.of("Long.MIN_VALUE", "Long.MAX_VALUE", "integer 0",
            "integer 1", "integer -1", "empty bulk string", "bulk string holding CR", "bulk string holding LF",
            "bulk string holding all 256 byte values", "null bulk string", "null array", "empty array",
            "empty simple string", "error", "depth 0", "depth 1 to 31", "depth 32 (the limit)");

    /** ADR-008 "identity": encode then parse in REPLY mode gives an equal value, whole and cut. */
    @Property
    void encodeThenParseGivesTheValueBack(@ForAll("valuesWithCuts") ValueCase c) {
        TestSupport.Outcome expected = new TestSupport.Outcome(List.of(c.value()), null, -1, false);
        TestSupport.Outcome whole = TryTimeLimit.run(
                () -> TestSupport.runWhole(RespParser.forReplies(RespLimits.defaults()), c.wire()));
        TestSupport.Outcome cut = TryTimeLimit.run(
                () -> TestSupport.run(RespParser.forReplies(RespLimits.defaults()), c.cuts().pieces(c.wire())));
        assertEquals(expected, whole, "whole");
        assertEquals(expected, cut, "cut " + c.cuts());

        for (String feature : valueFeatures(c.value())) {
            Statistics.label("value features").collect(feature);
        }
        Statistics.label("value features").coverage(cov -> VALUE_FEATURES.forEach(f -> cov.check(f).count(AT_LEAST_ONCE)));
    }

    static Set<String> valueFeatures(RespValue root) {
        Set<String> out = new LinkedHashSet<>();
        int depth = RespArbitraries.depth(root);
        out.add(depth == 0 ? "depth 0" : depth == 32 ? "depth 32 (the limit)" : depth < 32 ? "depth 1 to 31" : "depth over 32");
        List<RespValue> todo = new ArrayList<>(List.of(root));
        while (!todo.isEmpty()) {
            RespValue v = todo.remove(todo.size() - 1);
            switch (v) {
                case IntegerValue i when i.value() == Long.MIN_VALUE -> out.add("Long.MIN_VALUE");
                case IntegerValue i when i.value() == Long.MAX_VALUE -> out.add("Long.MAX_VALUE");
                case IntegerValue i when i.value() == 0 -> out.add("integer 0");
                case IntegerValue i when i.value() == 1 -> out.add("integer 1");
                case IntegerValue i when i.value() == -1 -> out.add("integer -1");
                case BulkString b -> {
                    byte[] bytes = b.toByteArray();
                    if (bytes.length == 0) {
                        out.add("empty bulk string");
                    }
                    boolean[] seen = new boolean[256];
                    int distinct = 0;
                    for (byte x : bytes) {
                        if (!seen[x & 0xFF]) {
                            seen[x & 0xFF] = true;
                            distinct++;
                        }
                    }
                    if (seen['\r']) {
                        out.add("bulk string holding CR");
                    }
                    if (seen['\n']) {
                        out.add("bulk string holding LF");
                    }
                    if (distinct == 256) {
                        out.add("bulk string holding all 256 byte values");
                    }
                }
                case NullBulkString n -> out.add("null bulk string");
                case NullArray n -> out.add("null array");
                case SimpleString s when s.toByteArray().length == 0 -> out.add("empty simple string");
                case ErrorValue e -> out.add("error");
                case ArrayValue a -> {
                    if (a.size() == 0) {
                        out.add("empty array");
                    }
                    todo.addAll(a.elements());
                }
                default -> {
                }
            }
        }
        return out;
    }

    // ---- 2. any cuts give the same list of values

    record ListCase(List<RespValue> expected, byte[] wire, Cuts cuts) {
        @Override
        public String toString() {
            return "wire='" + ErrorText.escape(wire, 10_000) + "' cuts=" + cuts;
        }
    }

    @Provide
    Arbitrary<ListCase> listsWithCuts() {
        return Combinators.combine(VALUE_32.list().ofMinSize(1).ofMaxSize(6).withSizeDistribution(RespArbitraries.UNIFORM),
                RespArbitraries.cuts()).as((values, c) ->
                new ListCase(values, RespArbitraries.concat(values.stream().map(RespEncoder::encode).toList()), c));
    }

    private static final List<String> CUT_PLACES = List.of("between CR and LF", "inside a number",
            "right after a type byte", "at the start of a payload", "inside a payload", "at the end of a payload",
            "inside a simple string or error", "between two values", "an empty piece", "one byte per piece");

    /** ADR-008 invariants 1 and 3: concatenated encodings, cut anywhere, give the same values. */
    @Property
    void cutStreamsGiveTheSameValues(@ForAll("listsWithCuts") ListCase c) {
        TestSupport.Outcome expected = new TestSupport.Outcome(c.expected(), null, -1, false);
        List<byte[]> pieces = c.cuts().pieces(c.wire());
        TestSupport.Outcome cut = TryTimeLimit.run(
                () -> TestSupport.run(RespParser.forReplies(RespLimits.defaults()), pieces));
        assertEquals(expected, cut, "cut " + c.cuts());

        Role[] roles = ReferenceParser.parseReplies(c.wire(), RespLimits.defaults()).roles();
        for (String place : cutPlaces(roles, c.cuts(), pieces)) {
            Statistics.label("cut places").collect(place);
        }
        Statistics.label("cut places").coverage(cov -> CUT_PLACES.forEach(p -> cov.check(p).count(AT_LEAST_ONCE)));
    }

    /** Where the cuts fell, from the roles the reference parser gave each byte. */
    static Set<String> cutPlaces(Role[] roles, Cuts cuts, List<byte[]> pieces) {
        Set<String> out = new LinkedHashSet<>();
        for (int at : cuts.at(roles.length)) {
            if (at <= 0 || at >= roles.length || roles[at - 1] == null || roles[at] == null) {
                continue;
            }
            Role before = roles[at - 1];
            Role after = roles[at];
            if (before == Role.CR && after == Role.LF) {
                out.add("between CR and LF");
            } else if (before == Role.NUMBER && after == Role.NUMBER) {
                out.add("inside a number");
            } else if (before == Role.TYPE && after == Role.NUMBER) {
                out.add("right after a type byte");
            } else if (before == Role.LF && after == Role.PAYLOAD) {
                out.add("at the start of a payload");
            } else if (before == Role.PAYLOAD && after == Role.PAYLOAD) {
                out.add("inside a payload");
            } else if (before == Role.PAYLOAD && after == Role.CR) {
                out.add("at the end of a payload");
            } else if (before == Role.TEXT && after == Role.TEXT) {
                out.add("inside a simple string or error");
            } else if (before == Role.INLINE && after == Role.INLINE) {
                out.add("inside an inline line");
            } else if (before == Role.LF && (after == Role.TYPE || after == Role.INLINE)) {
                out.add("between two values");
            }
        }
        if (pieces.stream().anyMatch(p -> p.length == 0)) {
            out.add("an empty piece");
        }
        if (cuts.how().equals("one byte per piece")) {
            out.add("one byte per piece");
        }
        return out;
    }

    // ---- 3. the parser agrees with the reference parser on valid, mutated and random streams

    record FeedCase(Stream stream, Cuts cuts) {
        @Override
        public String toString() {
            return stream + " cuts=" + cuts;
        }
    }

    @Provide
    Arbitrary<FeedCase> streamsWithCuts() {
        return Combinators.combine(RespArbitraries.streams(), RespArbitraries.cuts()).as(FeedCase::new);
    }

    private static final List<String> OUTCOMES = outcomes();

    private static List<String> outcomes() {
        List<String> out = new ArrayList<>();
        for (String mode : List.of("REPLY", "REQUEST")) {
            out.add(mode + " complete values only");
            out.add(mode + " partial item at the end");
            for (Kind k : Kind.values()) {
                boolean possible = mode.equals("REPLY") ? k != Kind.INLINE && k != Kind.CROSS_PROTOCOL : k != Kind.TOO_DEEP;
                if (possible) {
                    out.add(mode + " " + k);
                }
            }
        }
        return out;
    }

    /**
     * The parser, fed in pieces, gives what the reference parser gives for the whole stream: the
     * same values, then the same error kind and offset, or the same partial state. Both modes,
     * default and small limits, valid, mutated and random streams. Covers ADR-008 invariant 1 for
     * errors (the "mutated streams" property) and checks the parser against an independent reading
     * of the ADR. Fails if any error kind is never produced in either mode.
     */
    @Property
    void parserAgreesWithTheReference(@ForAll("streamsWithCuts") FeedCase c) {
        Stream s = c.stream();
        ReferenceParser.Result reference = ReferenceParser.parse(s.input(), s.request(), s.limits());
        TestSupport.Outcome actual = TryTimeLimit.run(
                () -> TestSupport.run(parser(s.request(), s.limits()), c.cuts().pieces(s.input())));
        assertEquals(reference.outcome(), actual, "against the reference parser");

        String mode = s.request() ? "REQUEST" : "REPLY";
        String outcome = actual.errorKind() != null ? actual.errorKind().toString()
                : actual.partial() ? "partial item at the end" : "complete values only";
        Statistics.label("outcome").collect(mode + " " + outcome);
        Statistics.label("source").collect(s.source() + (s.mutations() > 0 ? " mutated" : ""));
        Statistics.label("limits").collect(s.limits().equals(RespLimits.defaults()) ? "defaults" : "some tight");
        Statistics.label("values before the end").collect(count(reference.values().size()));
        Statistics.label("stream length").collect(s.input().length == 0 ? "0" : s.input().length < 50 ? "1 to 49"
                : s.input().length < 500 ? "50 to 499" : "500 or more");
        Statistics.label("outcome").coverage(cov -> OUTCOMES.forEach(o -> cov.check(o).count(AT_LEAST_ONCE)));
    }

    private static String count(int n) {
        return n == 0 ? "none" : n == 1 ? "one" : "several";
    }

    // ---- 4. several values in one buffer, then a partial one

    record PartialCase(List<RespValue> complete, RespValue last, int cut) {
        @Override
        public String toString() {
            return complete.size() + " complete values, then '" + ErrorText.escape(RespEncoder.encode(last), 10_000)
                    + "' cut after " + cut + " bytes; values=" + complete;
        }
    }

    @Provide
    Arbitrary<PartialCase> severalThenPartial() {
        Arbitrary<Double> where = Arbitraries.doubles().between(0, 1).withSpecialValue(0.0).withSpecialValue(1.0);
        return Combinators.combine(
                VALUE_32.list().ofMinSize(1).ofMaxSize(5).withSizeDistribution(RespArbitraries.UNIFORM), VALUE_32, where).as((complete, last, f) -> {
            int n = RespEncoder.encode(last).length; // at least 3 bytes ("+\r\n")
            return new PartialCase(complete, last, 1 + (int) Math.min(n - 2, Math.floor(f * (n - 1))));
        });
    }

    /**
     * ADR-008 invariant 3: values sharing a buffer come out one per call, in order, each leaving the
     * position just after it; a trailing partial value is kept and completed by the next piece.
     */
    @Property
    void severalValuesInOneBufferComeOutInOrder(@ForAll("severalThenPartial") PartialCase c) {
        TryTimeLimit.run(() -> {
            List<byte[]> wires = c.complete().stream().map(RespEncoder::encode).toList();
            byte[] lastWire = RespEncoder.encode(c.last());
            List<byte[]> parts = new ArrayList<>(wires);
            parts.add(Arrays.copyOf(lastWire, c.cut()));
            ByteBuffer buf = ByteBuffer.wrap(RespArbitraries.concat(parts));
            RespParser p = RespParser.forReplies(RespLimits.defaults());

            int boundary = 0;
            for (int i = 0; i < wires.size(); i++) {
                boundary += wires.get(i).length;
                assertEquals(c.complete().get(i), p.next(buf), "value " + i);
                assertEquals(boundary, buf.position(), "position after value " + i);
                assertFalse(p.hasPartialValue(), "partial after value " + i);
            }
            assertNull(p.next(buf), "the last value is incomplete");
            assertEquals(buf.limit(), buf.position(), "the partial value's bytes are consumed");
            assertTrue(p.hasPartialValue(), "partial value kept");

            ByteBuffer rest = ByteBuffer.wrap(Arrays.copyOfRange(lastWire, c.cut(), lastWire.length));
            assertEquals(c.last(), p.next(rest), "the rest completes the last value");
            assertEquals(rest.limit(), rest.position());
            assertFalse(p.hasPartialValue());
            return null;
        });
        Statistics.label("complete values in the buffer").collect(c.complete().size());
    }

    // ---- 5. returned values do not change when the input buffer is reused

    /**
     * ADR-008 invariant 5: after every call to next, every byte the parser has consumed is
     * overwritten with random bytes (the unread rest of the piece is kept); every value returned so
     * far must still equal what the reference parser gives.
     */
    @Property
    void returnedValuesSurviveBufferReuse(@ForAll("streamsWithCuts") FeedCase c, @ForAll long noiseSeed) {
        Stream s = c.stream();
        List<RespValue> expected = ReferenceParser.parse(s.input(), s.request(), s.limits()).values();
        List<RespValue> got = TryTimeLimit.run(() -> {
            Random noise = new Random(noiseSeed);
            RespParser p = parser(s.request(), s.limits());
            List<byte[]> pieces = c.cuts().pieces(s.input());
            byte[] array = new byte[pieces.stream().mapToInt(x -> x.length).max().orElse(0)];
            List<RespValue> values = new ArrayList<>();
            for (byte[] piece : pieces) {
                System.arraycopy(piece, 0, array, 0, piece.length);
                ByteBuffer buf = ByteBuffer.wrap(array, 0, piece.length);
                while (true) {
                    RespValue v;
                    try {
                        v = p.next(buf);
                    } catch (RespProtocolException e) {
                        return values;
                    }
                    int pos = buf.position();
                    noise.nextBytes(array);
                    System.arraycopy(piece, pos, array, pos, piece.length - pos);
                    if (v == null) {
                        break;
                    }
                    values.add(v);
                    assertTrue(values.size() <= expected.size(), "more values than the reference");
                    assertEquals(expected.subList(0, values.size()), values, "values after the buffer was overwritten");
                }
            }
            return values;
        });
        assertEquals(expected, got);
        Statistics.label("values returned").collect(count(got.size()));
    }

    // ---- 6. linear work: every byte is examined once

    /**
     * ADR-008 invariant 2: however the input is cut, each consumed byte is examined exactly once
     * (test hook {@code bytesExamined}); the byte that fails a state rule is examined but not
     * consumed. A parser that re-read kept bytes on a later call would count them again.
     */
    @Property
    void eachByteIsExaminedOnce(@ForAll("streamsWithCuts") FeedCase c) {
        Stream s = c.stream();
        long[] counts = TryTimeLimit.run(() -> {
            RespParser p = parser(s.request(), s.limits());
            TestSupport.Outcome o = TestSupport.run(p, c.cuts().pieces(s.input()));
            boolean failedInAState = o.errorKind() != null && o.errorKind() != Kind.VALUE_TOO_LARGE;
            return new long[] {p.offset() + (failedInAState ? 1 : 0), p.bytesExamined()};
        });
        assertEquals(counts[0], counts[1], "bytes examined");
        Statistics.label("pieces").collect(c.cuts().how());
    }

    // ---- 7. requests: arrays and inline commands

    record CommandCase(List<Item> items, byte[] wire, Cuts cuts) {
        List<RespValue> expected() {
            return items.stream().map(Item::expected).filter(Objects::nonNull).toList();
        }

        @Override
        public String toString() {
            return "wire='" + ErrorText.escape(wire, 10_000) + "' cuts=" + cuts;
        }
    }

    @Provide
    Arbitrary<CommandCase> commandsWithCuts() {
        return Combinators.combine(RespArbitraries.requestItem(false).list().ofMinSize(1).ofMaxSize(5).withSizeDistribution(RespArbitraries.UNIFORM),
                RespArbitraries.cuts()).as((items, c) ->
                new CommandCase(items, RespArbitraries.concat(items.stream().map(Item::wire).toList()), c));
    }

    /**
     * ADR-008 scope: generated commands, as arrays of bulk strings and as inline lines, come out as
     * arrays of bulk strings; *0, *-1 and blank lines are skipped. Cut anywhere.
     */
    @Property
    void commandsRoundTripAsArraysAndInline(@ForAll("commandsWithCuts") CommandCase c) {
        TestSupport.Outcome expected = new TestSupport.Outcome(c.expected(), null, -1, false);
        TestSupport.Outcome cut = TryTimeLimit.run(
                () -> TestSupport.run(RespParser.forRequests(RespLimits.defaults()), c.cuts().pieces(c.wire())));
        assertEquals(expected, cut, "cut " + c.cuts());

        for (Item item : c.items()) {
            String form = item.expected() == null ? "skipped" : item.wire()[0] == '*' ? "array" : "inline";
            Statistics.label("request forms").collect(form);
        }
        Statistics.label("request forms").coverage(cov -> {
            cov.check("array").count(AT_LEAST_ONCE);
            cov.check("inline").count(AT_LEAST_ONCE);
            cov.check("skipped").count(AT_LEAST_ONCE);
        });
    }
}
