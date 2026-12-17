package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.assertError;
import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.concat;
import static io.github.garima24112000.strata.protocol.TestSupport.limits;
import static io.github.garima24112000.strata.protocol.TestSupport.parseOne;
import static io.github.garima24112000.strata.protocol.TestSupport.repeat;
import static io.github.garima24112000.strata.protocol.TestSupport.runWhole;
import static io.github.garima24112000.strata.protocol.TestSupport.withDepth;
import static io.github.garima24112000.strata.protocol.TestSupport.withLine;
import static io.github.garima24112000.strata.protocol.TestSupport.withValueBytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every row of ADR-008's error table, the limits at their edges, and the precedence rules. */
class ParserErrorTest {

    private static RespParser replies() {
        return RespParser.forReplies(RespLimits.defaults());
    }

    private static RespParser requests() {
        return RespParser.forRequests(RespLimits.defaults());
    }

    /** Input written with {@code ~} for CR and {@code |} for LF, to keep the table readable. */
    private static byte[] wire(String s) {
        return bytes(s.replace('~', '\r').replace('|', '\n'));
    }

    @ParameterizedTest(name = "REPLY {0} -> {1} at {2}")
    @CsvSource(delimiter = ' ', value = {
        // BAD_TYPE
        "? BAD_TYPE 0",
        "| BAD_TYPE 0",
        "~| BAD_TYPE 0",
        "+OK~|! BAD_TYPE 5",
        "*1~|? BAD_TYPE 4",
        // BAD_NUMBER: integers
        ":~| BAD_NUMBER 1",
        ":-~| BAD_NUMBER 2",
        ":+~| BAD_NUMBER 2",
        ":+0~| BAD_NUMBER 2",
        ":-0~| BAD_NUMBER 2",
        ":01~| BAD_NUMBER 2",
        ":00~| BAD_NUMBER 2",
        ":1a~| BAD_NUMBER 2",
        ":--1~| BAD_NUMBER 2",
        ":1-~| BAD_NUMBER 2",
        ":9223372036854775808~| BAD_NUMBER 19",
        ":-9223372036854775809~| BAD_NUMBER 20",
        // BAD_NUMBER: lengths
        "$~| BAD_NUMBER 1",
        "$+1~| BAD_NUMBER 1",
        "$01~| BAD_NUMBER 2",
        "$-0~| BAD_NUMBER 2",
        "$-~| BAD_NUMBER 2",
        "$-x BAD_NUMBER 2",
        "$-1x BAD_NUMBER 3",
        "$1x~| BAD_NUMBER 2",
        "*x BAD_NUMBER 1",
        "*01~| BAD_NUMBER 2",
        // BAD_LENGTH
        "$-2~| BAD_LENGTH 2",
        "$-12~| BAD_LENGTH 3",
        "$-10~| BAD_LENGTH 3",
        "*-2~| BAD_LENGTH 2",
        "$67108865~| BAD_LENGTH 8",
        "*1048577~| BAD_LENGTH 7",
        // BAD_LINE_END
        "+OK| BAD_LINE_END 3",
        "+OK~X BAD_LINE_END 4",
        "+OK~~ BAD_LINE_END 4",
        "-ERR| BAD_LINE_END 4",
        ":1| BAD_LINE_END 2",
        ":1~X BAD_LINE_END 3",
        "$3| BAD_LINE_END 2",
        "$3~X BAD_LINE_END 3",
        "$3~|abcX BAD_LINE_END 7",
        "$3~|abc~X BAD_LINE_END 8",
        "$0~|| BAD_LINE_END 4",
    })
    void replyErrors(String input, Kind kind, long offset) {
        assertError(replies(), wire(input), kind, offset);
    }

    @Test
    void valuesBeforeTheErrorAreReturnedFirst() {
        TestSupport.Outcome outcome = runWhole(replies(), wire("+a~|:1~|?"));
        assertEquals(List.of(SimpleString.ofAscii("a"), new IntegerValue(1)), outcome.values());
        assertEquals(Kind.BAD_TYPE, outcome.errorKind());
        assertEquals(8, outcome.errorOffset());
    }

    @Test
    void overLongNumbersFailAtTheDigitThatBreaksARule() {
        // There is no number-line length limit; these show none is needed (ADR-008, section 4).
        assertError(replies(), wire(":12345678901234567890~|"), Kind.BAD_NUMBER, 20); // 20th digit overflows
        assertError(replies(), wire(":-12345678901234567890~|"), Kind.BAD_NUMBER, 21);
        assertError(replies(), wire(":000000000000000000000000~|"), Kind.BAD_NUMBER, 2);
        assertError(replies(), wire("$123456789012345678901234567890~|"), Kind.BAD_LENGTH, 9); // 123456789 > 64 MiB
        assertError(replies(), wire("*10000000~|"), Kind.BAD_LENGTH, 8); // 8 digits > 2^20
        // With the largest allowed limits, lengths still fail before any arithmetic overflow.
        RespLimits huge = limits(RespLimits.MAX_ARRAY_SIZE, RespLimits.MAX_ARRAY_SIZE, Long.MAX_VALUE, 32, 64);
        assertError(RespParser.forReplies(huge), wire("$99999999999999999999~|"), Kind.BAD_LENGTH, 10);
    }

    @Test
    void lengthAndCountLimitsAcceptExactlyTheLimit() {
        TestSupport.Outcome bulk = runWhole(replies(), wire("$67108864~|"));
        assertTrue(bulk.partial(), "a declared 64 MiB bulk is accepted and waits for data");
        TestSupport.Outcome count = runWhole(replies(), wire("*1048576~|"));
        assertTrue(count.partial());
        assertError(RespParser.forReplies(limits(0, 0, 100, 32, 64)), wire("$1"), Kind.BAD_LENGTH, 1);
        assertError(RespParser.forReplies(limits(0, 0, 100, 32, 64)), wire("*1"), Kind.BAD_LENGTH, 1);
    }

    @Test
    void lineLimitCountsContentOnlyNotCrOrLf() throws RespProtocolException {
        assertEquals(SimpleString.ofAscii("abcd"), parseOne(RespParser.forReplies(withLine(4)), wire("+abcd~|")));
        assertEquals(ErrorValue.ofAscii("abcd"), parseOne(RespParser.forReplies(withLine(4)), wire("-abcd~|")));
        assertError(RespParser.forReplies(withLine(4)), wire("+abcde~|"), Kind.LINE_TOO_LONG, 5);
        assertError(RespParser.forReplies(withLine(4)), wire("-abcde~|"), Kind.LINE_TOO_LONG, 5);
        // a bare LF past the limit is not content: it is a bad line end
        assertError(RespParser.forReplies(withLine(4)), wire("+abcd|"), Kind.BAD_LINE_END, 5);
    }

    @Test
    void defaultLineLimitIs64KiB() throws RespProtocolException {
        byte[] ok = concat(bytes("+"), repeat('a', 65536), bytes("\r\n"));
        assertEquals(65536, ((SimpleString) parseOne(replies(), ok)).length());
        byte[] tooLong = concat(bytes("+"), repeat('a', 65537), bytes("\r\n"));
        assertError(replies(), tooLong, Kind.LINE_TOO_LONG, 65537);
    }

    @Test
    void depthLimitIsCheckedAtTheStarEvenForEmptyAndNullArrays() throws RespProtocolException {
        RespValue twoDeep = parseOne(RespParser.forReplies(withDepth(2)), wire("*1~|*1~|:1~|"));
        assertEquals(ArrayValue.of(ArrayValue.of(new IntegerValue(1))), twoDeep);
        assertError(RespParser.forReplies(withDepth(2)), wire("*1~|*1~|*0~|"), Kind.TOO_DEEP, 8);
        assertError(RespParser.forReplies(withDepth(2)), wire("*1~|*1~|*-1~|"), Kind.TOO_DEEP, 8);
        assertError(RespParser.forReplies(withDepth(1)), wire("*1~|*0~|"), Kind.TOO_DEEP, 4);
    }

    @Test
    void defaultDepthIs32() throws RespProtocolException {
        String open32 = "*1~|".repeat(32);
        RespValue v = parseOne(replies(), wire(open32 + ":7~|"));
        int depth = 0;
        while (v instanceof ArrayValue a) {
            depth++;
            v = a.elements().get(0);
        }
        assertEquals(32, depth);
        assertError(replies(), wire(open32 + "*0~|"), Kind.TOO_DEEP, 128);
    }

    @Test
    void valueLimitCountsEveryByteOfTheItemAndResetsPerItem() throws RespProtocolException {
        // "$4\r\nhell\r\n" is exactly 10 bytes
        RespParser p = RespParser.forReplies(withValueBytes(10));
        TestSupport.Outcome two = runWhole(p, wire("$4~|hell~|$4~|hell~|"));
        assertEquals(List.of(BulkString.ofAscii("hell"), BulkString.ofAscii("hell")), two.values());
        assertFalse(two.partial());
        assertError(RespParser.forReplies(withValueBytes(10)), wire("$5~|hello~|"), Kind.VALUE_TOO_LARGE, 10);
    }

    @Test
    void valueLimitStopsAPayloadCopyAtTheLimit() {
        // payload occupies offsets 4..8; the 7th byte of the item (offset 6) is past a 6-byte limit
        assertError(RespParser.forReplies(withValueBytes(6)), wire("$5~|hello~|"), Kind.VALUE_TOO_LARGE, 6);
        // same for the second item in a stream: it starts at 8, so it fails at 8 + 8 = 16
        TestSupport.Outcome o = runWhole(RespParser.forReplies(withValueBytes(8)), wire("$2~|ab~|$6~|abcdef~|"));
        assertEquals(List.of(BulkString.ofAscii("ab")), o.values());
        assertEquals(Kind.VALUE_TOO_LARGE, o.errorKind());
        assertEquals(16, o.errorOffset());
    }

    @Test
    void valueLimitIsChecked() {
        assertError(RespParser.forReplies(withValueBytes(3)), wire("+abc~|"), Kind.VALUE_TOO_LARGE, 3);
    }

    // ---- which rule wins when one byte breaks two (ADR-008, section 9)

    @Test
    void valueLimitWinsOverEveryOtherRule() {
        // the byte at offset 3 is both past a 3-byte limit and not the LF after a CR
        assertError(RespParser.forReplies(withValueBytes(3)), wire("+a~X"), Kind.VALUE_TOO_LARGE, 3);
        // the byte at offset 4 is both past a 4-byte limit and a bad type byte inside an array
        assertError(RespParser.forReplies(withValueBytes(4)), wire("*1~|?"), Kind.VALUE_TOO_LARGE, 4);
    }

    @Test
    void lineLimitWinsOverInlineByteRules() {
        RespParser p = RespParser.forRequests(withLine(3));
        assertError(p, wire("abc\0"), Kind.LINE_TOO_LONG, 3);
        assertError(RespParser.forRequests(withLine(3)), wire("abc\""), Kind.LINE_TOO_LONG, 3);
        assertError(RespParser.forRequests(withLine(3)), wire("ab\0"), Kind.INLINE, 2);
    }

    @Test
    void crossProtocolLosesToTheLineLimitOnlyWhenTheEndingSpaceIsPastIt() {
        // "  POST" is 6 content bytes; the space after it is the 7th, past a 6-byte limit
        assertError(RespParser.forRequests(withLine(6)), wire("  POST x"), Kind.LINE_TOO_LONG, 6);
        // a CR is not content, so the same word ended by CR is caught as cross-protocol
        assertError(RespParser.forRequests(withLine(6)), wire("  POST~|"), Kind.CROSS_PROTOCOL, 6);
    }

    @Test
    void badLineEndWinsOverInlineByteRules() {
        assertError(requests(), wire("PI~\""), Kind.BAD_LINE_END, 3);
        assertError(requests(), wire("PI~\0"), Kind.BAD_LINE_END, 3);
    }

    @Test
    void dollarMinusInsideARequestFailsAtTheMinus() {
        RespProtocolException e = assertError(requests(), wire("*1~|$-"), Kind.BAD_LENGTH, 5);
        assertEquals("invalid bulk length", e.reason());
        assertError(requests(), wire("*1~|$-1~|"), Kind.BAD_LENGTH, 5);
        assertError(requests(), wire("*2~|$1~|a~|$-1~|"), Kind.BAD_LENGTH, 12);
    }

    @ParameterizedTest(name = "REQUEST {0} -> {1} at {2}")
    @CsvSource(delimiter = ' ', value = {
        "*1~|*1~| BAD_TYPE 4",
        "*1~|:1~| BAD_TYPE 4",
        "*1~|+OK~| BAD_TYPE 4",
        "*1~|~ BAD_TYPE 4",
        "*-2~| BAD_LENGTH 2",
        "*+1~| BAD_NUMBER 1",
        "*1~|$1x BAD_NUMBER 6",
        "*1~|$+1 BAD_NUMBER 5",
        "*1~|$1~|ab BAD_LINE_END 9",
        "*1| BAD_LINE_END 2",
    })
    void requestErrors(String input, Kind kind, long offset) {
        assertError(requests(), wire(input), kind, offset);
    }

    @Test
    void reasonsNeverCarryRawClientBytes() {
        RespProtocolException cr = assertError(requests(), wire("*1~|~"), Kind.BAD_TYPE, 4);
        assertEquals("expected '$', got '\\x0d'", cr.reason());
        RespProtocolException lf = assertError(replies(), wire("|"), Kind.BAD_TYPE, 0);
        assertEquals("invalid type byte '\\x0a'", lf.reason());
        RespProtocolException high = assertError(replies(), new byte[] {(byte) 0xFF}, Kind.BAD_TYPE, 0);
        assertEquals("invalid type byte '\\xff'", high.reason());
        assertEquals(ErrorValue.ofAscii("ERR Protocol error: invalid type byte '\\xff'"), high.toReply());
    }

    @Test
    void aFailedParserRefusesFurtherInputWithoutReadingIt() {
        RespParser p = replies();
        assertError(p, wire("?"), Kind.BAD_TYPE, 0);
        java.nio.ByteBuffer more = java.nio.ByteBuffer.wrap(wire("+OK~|"));
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> p.next(more));
        assertInstanceOf(RespProtocolException.class, e.getCause());
        assertEquals(0, more.position());
        assertFalse(p.hasPartialValue());
    }
}
