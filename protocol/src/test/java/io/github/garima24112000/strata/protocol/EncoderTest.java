package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** ADR-008, sections 2, 3 and 10. */
class EncoderTest {

    @Test
    void simpleStringsAndErrorsCannotHoldCrOrLf() {
        assertThrows(IllegalArgumentException.class, () -> SimpleString.ofAscii("a\rb"));
        assertThrows(IllegalArgumentException.class, () -> SimpleString.of(bytes("a\nb")));
        assertThrows(IllegalArgumentException.class, () -> ErrorValue.ofAscii("ERR\r\n"));
        assertThrows(IllegalArgumentException.class, () -> ErrorValue.of(bytes("\n")));
        assertThrows(IllegalArgumentException.class, () -> BulkString.ofAscii("é"));
    }

    @Test
    void encodedLengthMatchesTheBytesWritten() {
        RespValue v = ArrayValue.of(new IntegerValue(Long.MIN_VALUE), BulkString.ofAscii("x"), NullBulkString.INSTANCE,
                ArrayValue.of(NullArray.INSTANCE, SimpleString.ofAscii("ok"), ErrorValue.ofAscii("ERR no")), ArrayValue.of());
        ByteBuffer out = ByteBuffer.allocate(1000);
        RespEncoder.encode(v, out);
        assertEquals(RespEncoder.encodedLength(v), out.position());
        assertEquals(RespEncoder.encode(v).length, out.position());
    }

    @Test
    void decimalLengthIsRightAtTheEdges() {
        long[] samples = {0, 9, 10, -1, -9, -10, 99, 100, Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 1};
        for (long n : samples) {
            assertEquals(Long.toString(n).length(), RespEncoder.decimalLength(n), Long.toString(n));
        }
    }

    @Test
    void aBufferTooSmallIsLeftUntouched() {
        ByteBuffer out = ByteBuffer.allocate(10);
        out.put((byte) 7);
        assertThrows(BufferOverflowException.class, () -> RespEncoder.encode(BulkString.ofAscii("hello"), out));
        assertEquals(1, out.position());
        byte[] expected = new byte[10];
        expected[0] = 7;
        assertArrayEquals(expected, out.array());
    }

    @Test
    void deeplyNestedValuesEncodeAndParseWithoutRecursion() throws RespProtocolException {
        int depth = 100_000;
        RespValue v = ArrayValue.of();
        for (int i = 0; i < depth; i++) {
            v = ArrayValue.of(v);
        }
        assertEquals(4L * (depth + 1), RespEncoder.encodedLength(v));
        byte[] wire = RespEncoder.encode(v);
        assertArrayEquals(bytes("*1\r\n"), Arrays.copyOfRange(wire, 0, 4));
        assertArrayEquals(bytes("*0\r\n"), Arrays.copyOfRange(wire, wire.length - 4, wire.length));

        // The parser also uses an explicit stack, so a large depth limit works too.
        RespLimits deep = new RespLimits(64, 64, Long.MAX_VALUE, depth + 1, 64);
        RespValue back = RespParser.forReplies(deep).next(ByteBuffer.wrap(wire));
        int levels = 0;
        while (back instanceof ArrayValue a && a.size() == 1) {
            levels++;
            back = a.elements().get(0);
        }
        assertEquals(depth, levels);
        assertSame(ArrayValue.EMPTY, back);
    }
}
