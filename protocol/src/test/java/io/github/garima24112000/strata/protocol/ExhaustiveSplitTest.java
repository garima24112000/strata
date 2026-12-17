package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.limits;
import static io.github.garima24112000.strata.protocol.TestSupport.withDepth;
import static io.github.garima24112000.strata.protocol.TestSupport.withLine;
import static io.github.garima24112000.strata.protocol.TestSupport.withValueBytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * ADR-008 invariant 1, exhaustively for short streams: every one-cut split, every two-cut split
 * (cuts may coincide or sit at the ends, giving empty pieces) and one byte at a time must give the
 * same values, then the same error kind and offset (or the same partial state), as the whole
 * stream. Pieces go through a reused buffer that is overwritten after each piece (invariant 5).
 */
class ExhaustiveSplitTest {

    record Case(String name, boolean request, RespLimits limits, byte[] input) {
        RespParser parser() {
            return request ? RespParser.forRequests(limits) : RespParser.forReplies(limits);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static Case reply(String name, RespLimits limits, String input) {
        return new Case("REPLY " + name, false, limits, bytes(input));
    }

    private static Case request(String name, RespLimits limits, String input) {
        return new Case("REQUEST " + name, true, limits, bytes(input));
    }

    static List<Case> cases() {
        RespLimits d = RespLimits.defaults();
        return List.of(
                // every type, nulls, empties, a payload holding CRLF and NUL, nesting
                reply("all types", d, "+OK\r\n-ERR x\r\n:-42\r\n$4\r\na\r\n\0\r\n$0\r\n\r\n$-1\r\n*-1\r\n*0\r\n"
                        + "*2\r\n*1\r\n:7\r\n$1\r\nz\r\n"),
                reply("edge integers", d, ":9223372036854775807\r\n:-9223372036854775808\r\n:+12\r\n:0\r\n"),
                reply("multi-digit lengths", d, "$12\r\nhello world!\r\n*10\r\n:1\r\n:2\r\n:3\r\n:4\r\n:5\r\n:6\r\n:7\r\n:8\r\n:9\r\n:0\r\n"),
                reply("partial at end", d, "*2\r\n:1\r\n$5\r\nhe"),
                reply("BAD_TYPE", d, "+OK\r\n?"),
                reply("BAD_NUMBER leading zero", d, ":12\r\n:01\r\n"),
                reply("BAD_NUMBER overflow", d, ":-9223372036854775809\r\n"),
                reply("BAD_LENGTH below -1", d, "$-1\r\n$-2\r\n"),
                reply("BAD_LENGTH over limit", d, "*1048577\r\n"),
                reply("BAD_LINE_END after CR", d, "+OK\rX"),
                reply("BAD_LINE_END after payload", d, "$3\r\nabcX"),
                reply("BAD_LINE_END bare LF in number", d, ":1\n"),
                reply("LINE_TOO_LONG", withLine(4), "+abcd\r\n-abcde\r\n"),
                reply("TOO_DEEP", withDepth(2), "*1\r\n*1\r\n:1\r\n*1\r\n*1\r\n*0\r\n"),
                reply("VALUE_TOO_LARGE mid-payload", withValueBytes(8), "$2\r\nab\r\n$6\r\nabcdef\r\n"),
                reply("VALUE_TOO_LARGE beats BAD_LINE_END", withValueBytes(3), "+a\rX"),
                reply("BAD_LENGTH zero limits", limits(0, 0, 100, 32, 64), "$0\r\n\r\n$1\r\n"),
                request("commands and skips", d, "*2\r\n$3\r\nGET\r\n$1\r\nk\r\n*0\r\n*-1\r\nPING\r\n  SET\tk v\n\r\n\n"),
                request("BAD_TYPE in command", d, "*1\r\n*1\r\n"),
                request("BAD_LENGTH dollar minus", d, "*1\r\n$-1\r\n"),
                request("BAD_NUMBER in command", d, "*1\r\n$1x"),
                request("INLINE quote", d, "PING\r\nGE\"T\r\n"),
                request("INLINE NUL", d, "PING\r\nA\0\r\n"),
                request("BAD_LINE_END inline CR", d, "PI\rNG\r\n"),
                request("CROSS_PROTOCOL Host", d, "GET / HTTP/1.1\r\nHost: x\r\n"),
                request("CROSS_PROTOCOL post", d, "  post /x\r\n"),
                request("LINE_TOO_LONG inline", withLine(4), "PING\r\nPINGS\r\n"),
                request("LINE_TOO_LONG beats INLINE", withLine(3), "abc\0"),
                request("partial array", d, "*1\r\n$3\r\nGE"),
                request("partial inline", d, "SET k v"));
    }

    static Stream<Case> caseStream() {
        return cases().stream();
    }

    @Test
    void theCasesCoverEveryErrorKind() {
        Set<Kind> seen = EnumSet.noneOf(Kind.class);
        for (Case c : cases()) {
            TestSupport.Outcome whole = TestSupport.runWhole(c.parser(), c.input());
            if (whole.errorKind() != null) {
                seen.add(whole.errorKind());
            }
        }
        assertEquals(EnumSet.allOf(Kind.class), seen);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("caseStream")
    void everySplitGivesTheWholeStreamsOutcome(Case c) {
        byte[] in = c.input();
        int n = in.length;
        TestSupport.Outcome whole = TestSupport.runWhole(c.parser(), in);
        assertFalse(whole.values().isEmpty() && whole.errorKind() == null && !whole.partial(),
                "a case should produce something");

        int splits = 0;
        for (int i = 0; i <= n; i++) {
            check(c, whole, List.of(slice(in, 0, i), slice(in, i, n)), "cut at " + i);
            splits++;
            for (int j = i; j <= n; j++) {
                check(c, whole, List.of(slice(in, 0, i), slice(in, i, j), slice(in, j, n)), "cuts at " + i + "," + j);
                splits++;
            }
        }
        List<byte[]> single = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            single.add(slice(in, i, i + 1));
        }
        check(c, whole, single, "one byte at a time");
        assertTrue(splits >= (n + 1) * (n + 2) / 2);
    }

    private static void check(Case c, TestSupport.Outcome expected, List<byte[]> pieces, String how) {
        TestSupport.Outcome actual = TestSupport.run(c.parser(), pieces);
        assertEquals(expected, actual, c.name() + ", " + how);
    }

    private static byte[] slice(byte[] in, int from, int to) {
        return Arrays.copyOfRange(in, from, to);
    }
}
