package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.command;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.protocol.ReferenceParser.Role;
import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks the test-only reference parser itself, so the properties compare against something known
 * to be right: on every hand-written stream of the exhaustive split test it agrees with the
 * expected outcomes, and on ADR-008's worked example it gives the documented value and byte roles.
 */
class ReferenceParserTest {

    static Stream<ExhaustiveSplitTest.Case> cases() {
        return ExhaustiveSplitTest.cases().stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void agreesWithTheParserOnEveryHandWrittenStream(ExhaustiveSplitTest.Case c) {
        TestSupport.Outcome parser = TestSupport.runWhole(c.parser(), c.input());
        TestSupport.Outcome reference = ReferenceParser.parse(c.input(), c.request(), c.limits()).outcome();
        assertEquals(parser, reference);
    }

    @Test
    void workedExampleGivesTheCommandAndRoles() {
        byte[] in = bytes("*3\r\n$3\r\nSET\r\n$3\r\nkey\r\n$5\r\nvalue\r\n");
        ReferenceParser.Result r = ReferenceParser.parseRequests(in, RespLimits.defaults());
        assertEquals(new TestSupport.Outcome(List.of(command("SET", "key", "value")), null, -1, false), r.outcome());
        Role t = Role.TYPE;
        Role n = Role.NUMBER;
        Role c = Role.CR;
        Role l = Role.LF;
        Role p = Role.PAYLOAD;
        assertArrayEquals(new Role[] {t, n, c, l, t, n, c, l, p, p, p, c, l, t, n, c, l, p, p, p, c, l,
            t, n, c, l, p, p, p, p, p, c, l}, r.roles());
    }

    @Test
    void stopsAtTheFirstBrokenRuleAndReportsPartialItems() {
        RespLimits d = RespLimits.defaults();
        assertEquals(new TestSupport.Outcome(List.of(), Kind.BAD_LENGTH, 5, false),
                ReferenceParser.parseRequests(bytes("*1\r\n$-1\r\n"), d).outcome());
        assertEquals(new TestSupport.Outcome(List.of(), null, -1, true),
                ReferenceParser.parseRequests(bytes("  "), d).outcome());
        assertEquals(new TestSupport.Outcome(List.of(), null, -1, false),
                ReferenceParser.parseRequests(bytes("*0\r\n\r\n"), d).outcome());
        assertEquals(new TestSupport.Outcome(List.of(new IntegerValue(Long.MIN_VALUE)), Kind.BAD_NUMBER, 42, false),
                ReferenceParser.parseReplies(bytes(":-9223372036854775808\r\n:9223372036854775808\r\n"), d).outcome());
    }
}
