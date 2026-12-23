package io.github.garima24112000.strata.engine;

/**
 * {@code HGETALL}'s reply while it is filled: each field's name, then its value, sharing the stored
 * arrays. It must be filled exactly: the header's count and the fields found agree (ADR-010, L-3).
 */
final class FieldArray {
    private final byte[][] out;
    private int next;

    FieldArray(long count) {
        this.out = new byte[Math.multiplyExact(Math.toIntExact(count), 2)][];
    }

    void add(Key field, byte[] value) {
        if (next == out.length) {
            throw new IllegalStateException("more fields than the header's count of " + out.length / 2);
        }
        out[next++] = field.shared();
        out[next++] = value;
    }

    byte[][] full() {
        if (next != out.length) {
            throw new IllegalStateException(next / 2 + " fields where the header's count is " + out.length / 2);
        }
        return out;
    }
}
