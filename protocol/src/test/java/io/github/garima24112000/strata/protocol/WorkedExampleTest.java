package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static io.github.garima24112000.strata.protocol.TestSupport.command;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.garima24112000.strata.protocol.RespParser.Snapshot;
import io.github.garima24112000.strata.protocol.RespParser.State;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-008's worked example: SET key value in three pieces, checking the kept state after each. */
class WorkedExampleTest {

    @Test
    void setKeyValueInThreePieces() throws RespProtocolException {
        byte[] wire = bytes("*3\r\n$3\r\nSET\r\n$3\r\nkey\r\n$5\r\nvalue\r\n");
        assertEquals(33, wire.length);
        RespParser p = RespParser.forRequests(RespLimits.defaults());

        // A: offsets 0-14, ends after the digit of "$3", before its CR
        ByteBuffer a = ByteBuffer.wrap(Arrays.copyOfRange(wire, 0, 15));
        assertNull(p.next(a));
        assertEquals(15, a.position());
        assertEquals(new Snapshot(State.NUM, 15, 3, 1, 0, 0, List.of(3), List.of(1)), p.snapshot());

        // B: offsets 15-20, ends between CR and LF after "key"
        ByteBuffer b = ByteBuffer.wrap(Arrays.copyOfRange(wire, 15, 21));
        assertNull(p.next(b));
        assertEquals(new Snapshot(State.BULK_LF, 21, 0, 0, 3, 3, List.of(3), List.of(1)), p.snapshot());

        // C: offsets 21-32
        ByteBuffer c = ByteBuffer.wrap(Arrays.copyOfRange(wire, 21, 33));
        assertEquals(command("SET", "key", "value"), p.next(c));
        assertEquals(12, c.position());
        assertEquals(State.START, p.snapshot().state());
        assertEquals(List.of(), p.snapshot().frameWants());
        assertFalse(p.hasPartialValue());
        assertNull(p.next(c));
    }

    @Test
    void aMultiDigitLengthCutBetweenItsDigits() throws RespProtocolException {
        RespParser p = RespParser.forReplies(RespLimits.defaults());
        assertNull(p.next(ByteBuffer.wrap(bytes("$1"))));
        assertEquals(1, p.snapshot().number());
        assertNull(p.next(ByteBuffer.wrap(bytes("2\r\nhello "))));
        assertEquals(12, p.snapshot().payloadDeclared());
        assertEquals(6, p.snapshot().payloadFilled());
        assertEquals(BulkString.ofAscii("hello world!"), p.next(ByteBuffer.wrap(bytes("world!\r\n"))));
    }
}
