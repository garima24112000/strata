package io.github.garima24112000.strata.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * RESP2 array with an unmodifiable list of elements. {@code equals}, {@code hashCode} and
 * {@code toString} recurse, so a value nested thousands of levels deep (which only code, not the
 * parser, can build) can overflow the stack in them; the encoder does not recurse (ADR-008).
 */
public final class ArrayValue implements RespValue {
    static final ArrayValue EMPTY = new ArrayValue(List.of());

    private final List<RespValue> elements;

    private ArrayValue(List<RespValue> elements) {
        this.elements = elements;
    }

    /** Copies the list; rejects null elements. */
    public static ArrayValue of(List<? extends RespValue> elements) {
        return new ArrayValue(List.copyOf(elements));
    }

    public static ArrayValue of(RespValue... elements) {
        return new ArrayValue(List.of(elements));
    }

    /** Takes ownership of a list nobody else will touch (parser only). */
    static ArrayValue owned(ArrayList<RespValue> elements) {
        return new ArrayValue(Collections.unmodifiableList(elements));
    }

    public List<RespValue> elements() {
        return elements;
    }

    public int size() {
        return elements.size();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ArrayValue other && elements.equals(other.elements);
    }

    @Override
    public int hashCode() {
        return elements.hashCode();
    }

    @Override
    public String toString() {
        return "ArrayValue" + elements;
    }
}
