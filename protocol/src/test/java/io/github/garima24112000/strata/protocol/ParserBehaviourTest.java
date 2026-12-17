package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.concat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** ADR-008 invariants 3, 4 and 5, and hasPartialValue, by example. */
class ParserBehaviourTest {

    private static RespParser replies() {
        return RespParser.forReplies(RespLimits.defaults());
    }

    @Test
    void severalValuesInOneBufferComeOutInOrderAndTheRestIsKept() throws RespProtocolException {
        RespParser p = replies();
        ByteBuffer buf = ByteBuffer.wrap(bytes("+a\r\n+b\r\n:1\r\n$1"));
        assertEquals(SimpleString.ofAscii("a"), p.next(buf));
        assertEquals(4, buf.position());
        assertEquals(SimpleString.ofAscii("b"), p.next(buf));
        assertEquals(8, buf.position());
        assertEquals(new IntegerValue(1), p.next(buf));
        assertEquals(12, buf.position());
        assertNull(p.next(buf));
        assertEquals(14, buf.position(), "the partial value's bytes are consumed into the parser");
        assertTrue(p.hasPartialValue());
        assertEquals(BulkString.ofAscii("x"), p.next(ByteBuffer.wrap(bytes("\r\nx\r\n"))));
        assertFalse(p.hasPartialValue());
    }

    @Test
    void anEmptyBufferReturnsNull() throws RespProtocolException {
        assertNull(replies().next(ByteBuffer.allocate(0)));
    }

    @Test
    void hasPartialValueIsTrueInsideAnyUnfinishedValue() throws RespProtocolException {
        String[] prefixes = {"+O", "+OK\r", ":1", "$5", "$5\r\nhel", "$5\r\nhello\r", "*1\r\n", "*2\r\n:1\r\n", "-"};
        for (String prefix : prefixes) {
            RespParser p = replies();
            assertNull(p.next(ByteBuffer.wrap(bytes(prefix))));
            assertTrue(p.hasPartialValue(), prefix);
        }
    }

    @Test
    void returnedValuesDoNotChangeWhenTheInputBufferIsReused() throws RespProtocolException {
        byte[] input = bytes("*2\r\n$5\r\nhello\r\n+world\r\n");
        RespValue v = replies().next(ByteBuffer.wrap(input));
        Arrays.fill(input, (byte) 'X');
        assertEquals(ArrayValue.of(BulkString.ofAscii("hello"), SimpleString.ofAscii("world")), v);
    }

    @Test
    void valuesCopyWhatTheyAreGivenAndWhatTheyHandOut() {
        byte[] source = bytes("abc");
        BulkString b = BulkString.of(source);
        source[0] = 'X';
        byte[] out = b.toByteArray();
        out[1] = 'Y';
        assertArrayEquals(bytes("abc"), b.toByteArray());
        assertTrue(b.asReadOnlyBuffer().isReadOnly());
    }

    @Test
    void bulkStringsAreBytesNotText() throws RespProtocolException {
        byte[] all = new byte[256];
        for (int i = 0; i < 256; i++) {
            all[i] = (byte) i;
        }
        byte[] invalidUtf8 = {(byte) 0xC3, (byte) 0x28, (byte) 0xFF, '\r', '\n', 0};
        for (byte[] payload : new byte[][] {all, invalidUtf8}) {
            BulkString value = BulkString.of(payload);
            byte[] wire = RespEncoder.encode(value);
            assertArrayEquals(concat(bytes("$" + payload.length + "\r\n"), payload, bytes("\r\n")), wire);
            RespValue back = replies().next(ByteBuffer.wrap(wire));
            assertArrayEquals(payload, ((BulkString) back).toByteArray());
        }
    }

    @Test
    void utf8TextStaysAsItsBytes() throws RespProtocolException {
        byte[] e = "é".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        RespValue back = replies().next(ByteBuffer.wrap(concat(bytes("+"), e, bytes("\r\n"))));
        assertEquals(2, ((SimpleString) back).length());
        assertArrayEquals(e, ((SimpleString) back).toByteArray());
    }

    @Test
    void aLargeBulkSplitAcrossManyPiecesArrivesIntact() throws RespProtocolException {
        byte[] payload = new byte[100_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        byte[] wire = RespEncoder.encode(BulkString.of(payload));
        RespParser p = replies();
        RespValue result = null;
        for (int from = 0; from < wire.length; from += 777) {
            RespValue v = p.next(ByteBuffer.wrap(wire, from, Math.min(777, wire.length - from)));
            if (v != null) {
                result = v;
            }
        }
        assertArrayEquals(payload, ((BulkString) result).toByteArray());
    }
}
