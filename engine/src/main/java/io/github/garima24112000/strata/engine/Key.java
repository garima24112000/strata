package io.github.garima24112000.strata.engine;

import java.util.Arrays;
import java.util.Objects;

/**
 * A key: a byte string with equality, hash code and order by content (ADR-003, section 1a).
 *
 * <p>{@code Key} is {@code Comparable}, unsigned lexicographic and consistent with {@code equals},
 * so that Java's {@code HashMap} turns a bucket of colliding keys into a tree searched in O(log n)
 * instead of a list scanned in O(n). A client cannot slow the maps down by choosing keys whose
 * hashes collide.
 *
 * <p>Ownership: {@link #of} takes the array without copying it. From then on nothing may change it;
 * the caller keeps no reference it reads or writes again. {@link #toByteArray} returns a copy; only a
 * reply that names a hash's fields gets the array itself ({@link #shared}), and replies never change theirs.
 */
public final class Key implements Comparable<Key> {
    private static final int SHOWN = 64;

    private final byte[] bytes;
    private final int hash;

    private Key(byte[] bytes) {
        this.bytes = bytes;
        this.hash = Arrays.hashCode(bytes);
    }

    /** A key over {@code bytes}, which the key now owns (not copied). */
    public static Key of(byte[] bytes) {
        return new Key(Objects.requireNonNull(bytes, "bytes"));
    }

    /** Number of bytes in the key. */
    public int length() {
        return bytes.length;
    }

    /** A copy of the key's bytes. */
    public byte[] toByteArray() {
        return bytes.clone();
    }

    /** The key's own array, for a reply: shared like a stored value, only read (ADR-003, section 1a). */
    byte[] shared() {
        return bytes;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Key k && hash == k.hash && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public int compareTo(Key other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    /** Printable ASCII as is, other bytes as {@code \xHH}, at most 64 bytes shown. */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(bytes.length, SHOWN); i++) {
            int b = bytes[i] & 0xff;
            if (b >= 0x20 && b < 0x7f && b != '\\') {
                out.append((char) b);
            } else {
                out.append(String.format("\\x%02x", b));
            }
        }
        if (bytes.length > SHOWN) {
            out.append("...(").append(bytes.length).append(" bytes)");
        }
        return out.toString();
    }
}
