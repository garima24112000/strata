package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.ErrorText;
import io.github.garima24112000.strata.protocol.RespEncoder;
import io.github.garima24112000.strata.protocol.RespValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** CommandCodec and ReplyCodec without sockets. */
@Tag("layer-independent")
@net.jqwik.api.Tag("layer-independent") // jqwik reads its own tag; starts no server, or tests virtual threads only: runs once, in :server:test
class CodecTest {

    private static Command decode(String... args) {
        List<RespValue> parts = new ArrayList<>();
        for (String a : args) {
            parts.add(BulkString.ofAscii(a));
        }
        return CommandCodec.decode(ArrayValue.of(parts));
    }

    @Test
    void namesAreCaseInsensitiveAndWritesAreWriteClass() {
        assertInstanceOf(Command.Ping.class, decode("pInG"));
        assertInstanceOf(Command.Set.class, decode("set", "k", "v"));
        assertTrue(decode("SET", "k", "v").writeClass());
        assertTrue(decode("del", "k").writeClass());
        assertTrue(!decode("GET", "k").writeClass());
        assertInstanceOf(Command.Quit.class, decode("quit", "ignored"));
        assertTrue(!CommandCodec.is("GÉT".getBytes(StandardCharsets.ISO_8859_1), "GET"));
    }

    @Test
    void replyEncodingMatchesTheProtocolEncoder() {
        List<Result> results = List.of(Result.OK, Result.PONG, Result.NIL, new Result.Int(-42), new Result.Err("ERR x"),
                new Result.Bulk("a\r\nb".getBytes(StandardCharsets.ISO_8859_1)), new Result.Bulk(new byte[20_000]));
        for (Result r : results) {
            assertArrayEquals(RespEncoder.encode(ReplyCodec.toResp(r)), ReplyCodec.encode(r), r.toString());
            assertEquals(ReplyCodec.encode(r).length, ReplyCodec.encodedLength(r));
        }
        assertEquals(2, ReplyCodec.payloadLength(Result.OK));
        assertEquals(3, ReplyCodec.payloadLength(new Result.Int(-42)));
        assertEquals(0, ReplyCodec.payloadLength(Result.NIL));
    }

    /** Any request becomes a command or a reject whose text is a valid error reply. */
    @Property(tries = 2_000)
    void anyRequestDecodesWithoutThrowingAndErrorsArePrintable(@ForAll @Size(min = 1, max = 6) List<byte[]> args) {
        List<RespValue> parts = new ArrayList<>();
        for (byte[] a : args) {
            parts.add(BulkString.of(a));
        }
        Command c = CommandCodec.decode(ArrayValue.of(parts));
        if (c instanceof Command.Reject r) {
            ErrorText.error(r.error()); // throws unless printable ASCII
            assertEquals(ReplyCodec.encode(new Result.Err(r.error())).length,
                    RespEncoder.encode(ErrorText.error(r.error())).length);
        }
    }
}
