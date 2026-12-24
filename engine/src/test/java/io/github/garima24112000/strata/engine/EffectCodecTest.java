package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.storage.LogWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The largest requests a client can send fit into one record (ADR-004, section 1). */
class EffectCodecTest {
    /** The server's limits for one request: 128 MiB, 1,048,576 parts, 64 MiB each ({@code RespLimits.defaults()}). */
    private static final long REQUEST = 128L << 20;
    private static final int PARTS = 1 << 20;
    /** A record's limit, without its length, checksum and tag. */
    private static final long RECORD = 136L << 20;

    private static final byte[] MIB = new byte[1 << 20];

    /** What a part takes in a request: {@code $<length>\r\n<bytes>\r\n}. */
    private static long part(int length) {
        return 1 + Integer.toString(length).length() + 2 + length + 2L;
    }

    private static Key key(int i) {
        return Key.of(new byte[] {(byte) (i >> 16), (byte) (i >> 8), (byte) i});
    }

    private static void assertFits(long request, Effect... effects) {
        assertTrue(request <= REQUEST + MIB.length, "about the largest request: " + request);
        long bytes = LogWriter.bytesOf(EffectCodec.toLog(new CommitRecord(1, 1, List.of(effects), 1)));
        assertTrue(bytes <= RECORD, bytes + " bytes for a request of " + request);
    }

    /** As many parts as allowed, as small as they can be, then parts of 1 MiB until the request is full. */
    private static byte[][] elements(int parts) {
        byte[][] all = new byte[parts][];
        long request = 0;
        for (int i = parts - 1; i >= 0; i--) {
            boolean large = request + part(MIB.length) + i * part(0) <= REQUEST;
            all[i] = large ? MIB : new byte[0];
            request += part(all[i].length);
        }
        return all;
    }

    @Test
    void theLargestPushFits() {
        byte[][] elements = elements(PARTS - 2);
        assertFits(Arrays.stream(elements).mapToLong(e -> part(e.length)).sum(),
                new Effect.ListWrite(key(0), new ListHeader(1, 0, elements.length, 1), 0, elements));
    }

    @Test
    void theLargestMsetFits() {
        int keys = (PARTS - 1) / 2;
        long request = 0;
        List<Effect> puts = new ArrayList<>();
        for (int i = 0; i < keys; i++) {
            boolean large = request + part(MIB.length) + (long) (keys - i) * (part(3) + part(0)) <= REQUEST;
            byte[] value = large ? MIB : new byte[0];
            puts.add(new Effect.Put(key(i), value, Expiry.NONE));
            request += part(3) + part(value.length);
        }
        assertFits(request, puts.toArray(Effect[]::new));
    }

    @Test
    void theLargestDelAndHsetFit() {
        Effect[] deletes = new Effect[PARTS - 1];
        for (int i = 0; i < deletes.length; i++) {
            deletes[i] = new Effect.Delete(key(i));
        }
        assertFits(PARTS * part(3), deletes);

        Key[] fields = new Key[(PARTS - 2) / 2];
        byte[][] values = elements(fields.length);
        long request = 0;
        for (int i = 0; i < fields.length; i++) {
            fields[i] = key(i);
            request += part(3) + part(values[i].length);
        }
        assertTrue(request > REQUEST, "more than one request can hold: " + request);
        Effect write = new Effect.HashWrite(key(0), new HashHeader(1, fields.length, 1), fields, values, new Key[0]);
        assertTrue(LogWriter.bytesOf(EffectCodec.toLog(new CommitRecord(1, 1, List.of(write), 1))) <= RECORD);
    }
}
