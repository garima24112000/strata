package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.parseOne;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Canonical forms, mostly the spec's own examples, checked in both directions (ADR-008, part B). */
class GoldenEncodingTest {

    static Stream<Arguments> golden() {
        return Stream.of(
                Arguments.of("+OK\r\n", SimpleString.ofAscii("OK")),
                Arguments.of("+\r\n", SimpleString.ofAscii("")),
                Arguments.of("-Error message\r\n", ErrorValue.ofAscii("Error message")),
                Arguments.of(":0\r\n", new IntegerValue(0)),
                Arguments.of(":1000\r\n", new IntegerValue(1000)),
                Arguments.of(":-123\r\n", new IntegerValue(-123)),
                Arguments.of(":9223372036854775807\r\n", new IntegerValue(Long.MAX_VALUE)),
                Arguments.of(":-9223372036854775808\r\n", new IntegerValue(Long.MIN_VALUE)),
                Arguments.of("$5\r\nhello\r\n", BulkString.ofAscii("hello")),
                Arguments.of("$0\r\n\r\n", BulkString.ofAscii("")),
                Arguments.of("$4\r\na\r\nb\r\n", BulkString.ofAscii("a\r\nb")),
                Arguments.of("$-1\r\n", NullBulkString.INSTANCE),
                Arguments.of("*0\r\n", ArrayValue.of()),
                Arguments.of("*-1\r\n", NullArray.INSTANCE),
                Arguments.of("*2\r\n$5\r\nhello\r\n$5\r\nworld\r\n",
                        ArrayValue.of(BulkString.ofAscii("hello"), BulkString.ofAscii("world"))),
                Arguments.of("*3\r\n:1\r\n:2\r\n:3\r\n",
                        ArrayValue.of(new IntegerValue(1), new IntegerValue(2), new IntegerValue(3))),
                Arguments.of("*2\r\n*3\r\n:1\r\n:2\r\n:3\r\n*2\r\n+Hello\r\n-World\r\n",
                        ArrayValue.of(
                                ArrayValue.of(new IntegerValue(1), new IntegerValue(2), new IntegerValue(3)),
                                ArrayValue.of(SimpleString.ofAscii("Hello"), ErrorValue.ofAscii("World")))),
                Arguments.of("*3\r\n$5\r\nhello\r\n$-1\r\n$5\r\nworld\r\n",
                        ArrayValue.of(BulkString.ofAscii("hello"), NullBulkString.INSTANCE, BulkString.ofAscii("world"))));
    }

    @ParameterizedTest
    @MethodSource("golden")
    void encodesToTheCanonicalBytes(String wire, RespValue value) {
        assertArrayEquals(bytes(wire), RespEncoder.encode(value));
        assertEquals(wire.length(), RespEncoder.encodedLength(value));
    }

    @ParameterizedTest
    @MethodSource("golden")
    void parsesTheCanonicalBytes(String wire, RespValue value) throws RespProtocolException {
        assertEquals(value, parseOne(RespParser.forReplies(RespLimits.defaults()), bytes(wire)));
    }

    @ParameterizedTest
    @MethodSource("golden")
    void parsesTheCanonicalBytesOneByteAtATime(String wire, RespValue value) {
        byte[] input = bytes(wire);
        java.util.List<byte[]> pieces = new java.util.ArrayList<>();
        for (byte b : input) {
            pieces.add(new byte[] {b});
        }
        TestSupport.Outcome outcome = TestSupport.run(RespParser.forReplies(RespLimits.defaults()), pieces);
        assertEquals(java.util.List.of(value), outcome.values());
    }

    @org.junit.jupiter.api.Test
    void acceptsAPlusSignInIntegerRepliesButNeverWritesOne() throws RespProtocolException {
        RespValue v = parseOne(RespParser.forReplies(RespLimits.defaults()), bytes(":+5\r\n"));
        assertEquals(new IntegerValue(5), v);
        assertArrayEquals(bytes(":5\r\n"), RespEncoder.encode(v));
    }
}
