package io.github.garima24112000.strata.engine;

/**
 * A committed list in memory (ADR-010, section 2): the elements at indexes [head, head + size) of one
 * generation, in a ring. The expiry is kept by the entry around it. Executor thread only.
 */
final class ListValue {
    final long generation;
    private long head;
    private final Ring<byte[]> elements;

    /** An empty list, about to receive its first elements from index {@code head}. */
    ListValue(long generation, long head, int expected) {
        this.generation = generation;
        this.head = head;
        this.elements = new Ring<>(expected);
    }

    long tail() {
        return head + elements.size();
    }

    ListHeader header(long at) {
        return new ListHeader(generation, head, tail(), at);
    }

    /** Copies the elements at indexes [from, to) to {@code out} from {@code offset}. */
    void copy(long from, long to, byte[][] out, int offset) {
        if (from < head || to > tail()) {
            throw new IllegalStateException("indexes [" + from + ", " + to + ") asked of a list holding [" + head + ", " + tail() + ")");
        }
        elements.copy((int) (from - head), (int) (to - from), out, offset);
    }

    /**
     * Applies a write of this generation: drops what the new header leaves out, puts each new
     * element at its index, and checks that the result is exactly the header's range. Doing it a
     * second time changes nothing.
     */
    void apply(Effect.ListWrite w) {
        ListHeader h = w.header();
        long below = Math.min(h.head() - head, elements.size());
        if (below > 0) {
            elements.removeFirst((int) below);
            head += below;
        }
        long above = Math.min(tail() - h.tail(), elements.size());
        if (above > 0) {
            elements.removeLast((int) above);
        }
        byte[][] added = w.elements();
        if (elements.isEmpty()) {
            head = w.first();
        }
        if (w.first() < head) {
            // Before the first element: from the highest index down.
            for (int i = added.length - 1; i >= 0; i--) {
                put(w.first() + i, added[i]);
            }
        } else {
            for (int i = 0; i < added.length; i++) {
                put(w.first() + i, added[i]);
            }
        }
        if (head != h.head() || tail() != h.tail()) {
            throw new IllegalStateException("after a list write the elements are [" + head + ", " + tail()
                    + ") but its header says [" + h.head() + ", " + h.tail() + ")");
        }
    }

    private void put(long index, byte[] element) {
        if (index == head - 1) {
            elements.addFirst(element);
            head--;
        } else if (index == tail()) {
            elements.addLast(element);
        } else if (index >= head && index < tail()) {
            elements.set((int) (index - head), element);
        } else {
            throw new IllegalStateException("a list write at index " + index + " leaves a hole beside [" + head + ", " + tail() + ")");
        }
    }
}
