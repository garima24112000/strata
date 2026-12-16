package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.assertError;
import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.command;
import static io.github.garima24112000.strata.protocol.TestSupport.concat;
import static io.github.garima24112000.strata.protocol.TestSupport.repeat;
import static io.github.garima24112000.strata.protocol.TestSupport.runWhole;
import static io.github.garima24112000.strata.protocol.TestSupport.withLine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.protocol.RespProtocolException.Kind;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** REQUEST mode: client arrays, skipped *0 / *-1, and inline commands (ADR-008, sections 1 and 5). */
class RequestModeTest {

    private static RespParser requests() {
        return RespParser.forRequests(RespLimits.defaults());
    }

    private static List<RespValue> values(String input) {
        TestSupport.Outcome o = runWhole(requests(), bytes(input));
        assertNull(o.errorKind(), "unexpected error " + o.errorKind() + " at " + o.errorOffset());
        assertFalse(o.partial(), "unexpected partial value");
        return o.values();
    }

    @Test
    void arrayCommandsAreArraysOfBulkStrings() {
        assertEquals(List.of(command("SET", "key", "value")),
                values("*3\r\n$3\r\nSET\r\n$3\r\nkey\r\n$5\r\nvalue\r\n"));
        assertEquals(List.of(command("GET", "")), values("*2\r\n$3\r\nGET\r\n$0\r\n\r\n"));
    }

    @Test
    void emptyAndNullArraysFromAClientAreSkippedSilently() {
        assertEquals(List.of(command("PING")), values("*0\r\n*-1\r\n*1\r\n$4\r\nPING\r\n*0\r\n"));
    }

    @Test
    void anythingButDollarInsideACommandIsRejected() {
        RespProtocolException e = assertError(requests(), bytes("*1\r\n*1\r\n"), Kind.BAD_TYPE, 4);
        assertEquals("expected '$', got '*'", e.reason());
        assertError(requests(), bytes("*1\r\n$-1\r\n"), Kind.BAD_LENGTH, 5);
    }

    // ---- inline

    @Test
    void inlineLinesBecomeArraysOfBulkStrings() {
        assertEquals(List.of(command("PING")), values("PING\r\n"));
        assertEquals(List.of(command("PING")), values("PING\n"));
        assertEquals(List.of(command("SET", "k", "v")), values("  SET\tk  \t v \r\n"));
        assertEquals(List.of(command("ECHO", "a\u000bb")), values("ECHO a\u000bb\r\n")); // only space and tab separate
    }

    @Test
    void emptyAndBlankInlineLinesAreSkipped() {
        assertEquals(List.of(), values("\r\n\n   \r\n\t\n"));
        assertEquals(List.of(command("PING"), command("PING")), values("\r\nPING\r\n\n*1\r\n$4\r\nPING\r\n"));
    }

    @Test
    void inlineAndArrayRequestsCanBePipelinedTogether() {
        assertEquals(List.of(command("PING"), command("GET", "a"), command("PING")),
                values("PING\r\n*2\r\n$3\r\nGET\r\n$1\r\na\r\nPING\n"));
    }

    @Test
    void aRequestStartingWithAnotherTypeByteIsInline() {
        assertEquals(List.of(command("$3"), command("+OK")), values("$3\r\n+OK\r\n"));
    }

    @Test
    void aCrNotDirectlyBeforeTheLfIsAnError() {
        assertError(requests(), bytes("PI\rNG\r\n"), Kind.BAD_LINE_END, 3);
        assertError(requests(), bytes("PING\r\r\n"), Kind.BAD_LINE_END, 5);
        assertError(requests(), bytes("\r \n"), Kind.BAD_LINE_END, 1);
    }

    @Test
    void quotesAndNulAreRejected() {
        RespProtocolException q = assertError(requests(), bytes("GET \"a\"\r\n"), Kind.INLINE, 4);
        assertEquals("quotes are not supported in inline requests", q.reason());
        assertError(requests(), bytes("GET 'a'\r\n"), Kind.INLINE, 4);
        RespProtocolException nul = assertError(requests(), bytes("GE\0T\r\n"), Kind.INLINE, 2);
        assertEquals("NUL byte in inline request", nul.reason());
    }

    @Test
    void inlineLineLimitCountsContentOnly() {
        TestSupport.Outcome ok = runWhole(RespParser.forRequests(withLine(4)), bytes("PING\r\nPING\n"));
        assertEquals(List.of(command("PING"), command("PING")), ok.values());
        RespProtocolException e = assertError(RespParser.forRequests(withLine(4)), bytes("PINGS\r\n"), Kind.LINE_TOO_LONG, 4);
        assertEquals("too big inline request", e.reason());
        // spaces are content
        assertError(RespParser.forRequests(withLine(4)), bytes("  A  \r\n"), Kind.LINE_TOO_LONG, 4);
    }

    @Test
    void defaultInlineLimitIs64KiB() {
        byte[] ok = concat(repeat('a', 65536), bytes("\r\n"));
        TestSupport.Outcome o = runWhole(requests(), ok);
        assertEquals(1, o.values().size());
        assertError(requests(), concat(repeat('a', 65537), bytes("\r\n")), Kind.LINE_TOO_LONG, 65536);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST / HTTP/1.1\r\n", "post /x\r\n", "PoSt\r\n", "POST\n", "POST\t/"})
    void postAsFirstWordIsACrossProtocolError(String input) {
        RespProtocolException e = assertError(requests(), bytes(input), Kind.CROSS_PROTOCOL, 4);
        assertEquals("possible cross-protocol attack (POST or Host:)", e.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Host: localhost\r\n", "HOST:\r\n", "host:\n", "hOsT: x"})
    void hostAsFirstWordIsACrossProtocolError(String input) {
        assertError(requests(), bytes(input), Kind.CROSS_PROTOCOL, 5);
    }

    @Test
    void crossProtocolGuardFiresAtTheEndOfTheFirstWordAfterLeadingSpaces() {
        assertError(requests(), bytes("  \tpost x"), Kind.CROSS_PROTOCOL, 7);
    }

    @Test
    void anHttpGetRequestLineIsReturnedButItsHostLineFails() {
        TestSupport.Outcome o = runWhole(requests(), bytes("GET / HTTP/1.1\r\nHost: example\r\n\r\nbody"));
        assertEquals(List.of(command("GET", "/", "HTTP/1.1")), o.values());
        assertEquals(Kind.CROSS_PROTOCOL, o.errorKind());
        assertEquals(21, o.errorOffset());
    }

    @Test
    void crossProtocolGuardIsExactAndFirstWordOnly() {
        assertEquals(List.of(command("Hostname", "x"), command("POSTS"), command("SET", "POST", "Host:")),
                values("Hostname x\r\nPOSTS\r\nSET POST Host:\r\n"));
    }

    @Test
    void hasPartialValueCoversPartlyReceivedInlineLines() throws RespProtocolException {
        RespParser p = requests();
        assertFalse(p.hasPartialValue());
        assertNull(p.next(ByteBuffer.wrap(bytes("  "))));
        assertTrue(p.hasPartialValue(), "only spaces received, but the line is unfinished");
        assertNull(p.next(ByteBuffer.wrap(bytes("PIN"))));
        assertTrue(p.hasPartialValue());
        assertNull(p.next(ByteBuffer.wrap(bytes("G\r"))));
        assertTrue(p.hasPartialValue());
        assertEquals(command("PING"), p.next(ByteBuffer.wrap(bytes("\n"))));
        assertFalse(p.hasPartialValue());
        assertNull(p.next(ByteBuffer.wrap(bytes("  \r\n"))));
        assertFalse(p.hasPartialValue(), "a blank line is skipped and leaves nothing partial");
    }
}
