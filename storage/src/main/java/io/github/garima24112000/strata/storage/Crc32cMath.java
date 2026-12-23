package io.github.garima24112000.strata.storage;

/**
 * CRC32C arithmetic that {@code java.util.zip.CRC32C} does not offer: going on from a known value, and moving a value
 * over bytes that follow. With it, the checksum of any part of a file comes from the checksums of two prefixes, without
 * reading the part (the method of zlib's {@code crc32_combine}).
 */
final class Crc32cMath {
    private static final int POLYNOMIAL = 0x82F63B78; // bits in reverse order, as the checksum uses them
    private static final int[] TABLE = new int[256];
    /** x to the power 2^n, modulo the polynomial. */
    private static final int[] POWERS = new int[32];

    static {
        for (int i = 0; i < TABLE.length; i++) {
            int value = i;
            for (int bit = 0; bit < 8; bit++) {
                value = timesX(value);
            }
            TABLE[i] = value;
        }
        POWERS[0] = 1 << 30; // x itself
        for (int n = 1; n < POWERS.length; n++) {
            POWERS[n] = multiply(POWERS[n - 1], POWERS[n - 1]);
        }
    }

    private Crc32cMath() {
    }

    private static int timesX(int value) {
        return (value & 1) != 0 ? (value >>> 1) ^ POLYNOMIAL : value >>> 1;
    }

    /** The checksum of some bytes and one more, from the checksum of those bytes. */
    static int append(int checksum, byte next) {
        int state = ~checksum;
        return ~(TABLE[(state ^ next) & 0xFF] ^ (state >>> 8));
    }

    /**
     * {@code shift(crc(A), length of B) ^ crc(B) == crc(AB)}.
     *
     * @param length less than 2^29
     */
    static int shift(int checksum, int length) {
        int factor = 1 << 31; // x to the power 0
        int n = 3; // a byte is 2^3 bits
        for (int rest = length; rest != 0; rest >>>= 1, n++) {
            if ((rest & 1) != 0) {
                factor = multiply(POWERS[n], factor);
            }
        }
        return multiply(factor, checksum);
    }

    private static int multiply(int a, int b) {
        int product = 0;
        int term = b;
        for (int bits = a; bits != 0; bits <<= 1) {
            if (bits < 0) {
                product ^= term;
            }
            term = timesX(term);
        }
        return product;
    }
}
