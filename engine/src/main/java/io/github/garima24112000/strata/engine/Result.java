package io.github.garima24112000.strata.engine;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** A command's result in engine terms. The server's codec turns it into RESP (ADR-002, section 2). */
public sealed interface Result {

    /** {@code +OK}. */
    Status OK = new Status("OK");
    /** {@code +PONG}. */
    Status PONG = new Status("PONG");
    /** The null bulk string. */
    Nil NIL = new Nil();

    /** The null array ({@code *-1}): a pop with a count of an absent key. */
    NilArray NIL_ARRAY = new NilArray();

    /** A status line such as {@code OK} or {@code PONG}. */
    record Status(String text) implements Result {
        public Status {
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * A bulk string. The array is shared with the store (ADR-003, section 1a): it is only read,
     * never changed. Equality is by content.
     */
    record Bulk(byte[] value) implements Result {
        public Bulk {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Bulk b && Arrays.equals(value, b.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "Bulk[" + new String(value, StandardCharsets.UTF_8) + "]";
        }
    }

    /** The null bulk string ({@code $-1}): no such key. */
    record Nil() implements Result {
    }

    /** The null array ({@code *-1}). */
    record NilArray() implements Result {
    }

    /** An integer reply. */
    record Int(long value) implements Result {
    }

    /**
     * An array of bulk strings and nils ({@code MGET}, {@code LRANGE}, {@code HGETALL}, pops with a count; ADR-009,
     * section 7a). Each element is the
     * stored value's own array, shared with the store and never changed (ADR-003, section 1a), or
     * null for nil: building it copies no value. The array of references is owned by the result
     * from construction on. Equality is by content.
     */
    record Array(byte[][] values) implements Result {
        public Array {
            Objects.requireNonNull(values, "values");
        }

        /** The number of elements. */
        public int size() {
            return values.length;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Array a && Arrays.deepEquals(values, a.values);
        }

        @Override
        public int hashCode() {
            return Arrays.deepHashCode(values);
        }

        @Override
        public String toString() {
            StringBuilder text = new StringBuilder("Array[");
            for (int i = 0; i < values.length && i < 16; i++) {
                text.append(i == 0 ? "" : ", ")
                        .append(values[i] == null ? "nil" : new String(values[i], StandardCharsets.UTF_8));
            }
            return text.append(values.length > 16 ? ", ... (" + values.length + ")]" : "]").toString();
        }
    }

    /** An error reply; {@code text} is everything after the {@code -}, starting with its code. */
    record Err(String text) implements Result {
        public Err {
            Objects.requireNonNull(text, "text");
        }
    }
}
