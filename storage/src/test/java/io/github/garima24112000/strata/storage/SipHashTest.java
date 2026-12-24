package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SipHash-2-4 against the values its authors published. */
class SipHashTest {
    /** Key 00 to 0f, message 00, 01, 02, ... */
    private static long hashOfFirst(int length) {
        byte[] message = new byte[length];
        for (int i = 0; i < length; i++) {
            message[i] = (byte) i;
        }
        return SipHash.hash(0x0706050403020100L, 0x0F0E0D0C0B0A0908L, message);
    }

    @Test
    void theExampleInThePaper() {
        assertEquals(0xa129ca6149be45e5L, hashOfFirst(15)); // appendix A
    }

    /** {@code vectors_sip64} of the reference code (github.com/veorq/SipHash, vectors.h), one line for each length from 0 to 63. */
    @Test
    void theVectorsOfTheReferenceCode() throws IOException {
        List<String> vectors;
        try (InputStream in = SipHashTest.class.getResourceAsStream("/siphash-2-4-64.hex")) {
            vectors = new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().toList();
        }
        assertEquals(64, vectors.size());
        for (int length = 0; length < 64; length++) {
            assertEquals(vectors.get(length), String.format("%016x", Long.reverseBytes(hashOfFirst(length))), "length " + length);
        }
    }
}
