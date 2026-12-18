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

    /** An integer reply. */
    record Int(long value) implements Result {
    }

    /** An error reply; {@code text} is everything after the {@code -}, starting with its code. */
    record Err(String text) implements Result {
        public Err {
            Objects.requireNonNull(text, "text");
        }
    }
}
