package io.github.garima24112000.strata.engine;

/**
 * An array ring that grows at both ends and is read by position (ADR-010, section 2): {@code
 * ArrayDeque} has no access by position. Its capacity is a power of two; it doubles when full and
 * halves when three quarters are empty, so a list that shrinks gives its memory back and each add or
 * remove costs O(1) on average. A removed slot is cleared, so it keeps nothing alive.
 */
final class Ring<E> {
    private static final int SMALLEST = 4;

    private Object[] slots;
    private int first;
    private int size;

    Ring() {
        this(SMALLEST);
    }

    /** A ring with room for {@code expected} elements. */
    Ring(int expected) {
        slots = new Object[capacityFor(expected)];
    }

    private static int capacityFor(int n) {
        if (n > 1 << 30) {
            throw new IllegalStateException("a ring holds at most 2^30 elements: " + n);
        }
        return n <= SMALLEST ? SMALLEST : Integer.highestOneBit(n - 1) << 1;
    }

    int size() {
        return size;
    }

    boolean isEmpty() {
        return size == 0;
    }

    int capacity() {
        return slots.length;
    }

    @SuppressWarnings("unchecked")
    E get(int i) {
        return (E) slots[slot(i)];
    }

    void set(int i, E value) {
        slots[slot(i)] = value;
    }

    E first() {
        return get(0);
    }

    E last() {
        return get(size - 1);
    }

    void addFirst(E value) {
        makeRoom();
        first = (first - 1) & (slots.length - 1);
        slots[first] = value;
        size++;
    }

    void addLast(E value) {
        makeRoom();
        slots[(first + size) & (slots.length - 1)] = value;
        size++;
    }

    void removeFirst() {
        removeFirst(1);
    }

    void removeLast() {
        removeLast(1);
    }

    /** Removes the first {@code n} elements. */
    void removeFirst(int n) {
        checkCount(n);
        for (int i = 0; i < n; i++) {
            slots[(first + i) & (slots.length - 1)] = null;
        }
        first = (first + n) & (slots.length - 1);
        size -= n;
        shrink();
    }

    /** Removes the last {@code n} elements. */
    void removeLast(int n) {
        checkCount(n);
        for (int i = size - n; i < size; i++) {
            slots[(first + i) & (slots.length - 1)] = null;
        }
        size -= n;
        shrink();
    }

    /** Copies elements [from, from + n) to {@code out} from {@code at}. */
    void copy(int from, int n, Object[] out, int at) {
        if (from < 0 || n < 0 || from + (long) n > size) {
            throw new IndexOutOfBoundsException("[" + from + ", +" + n + ") of " + size);
        }
        int start = (first + from) & (slots.length - 1);
        int run = Math.min(n, slots.length - start);
        System.arraycopy(slots, start, out, at, run);
        System.arraycopy(slots, 0, out, at + run, n - run);
    }

    private int slot(int i) {
        if (i < 0 || i >= size) {
            throw new IndexOutOfBoundsException(i + " of " + size);
        }
        return (first + i) & (slots.length - 1);
    }

    private void checkCount(int n) {
        if (n < 0 || n > size) {
            throw new IndexOutOfBoundsException("remove " + n + " of " + size);
        }
    }

    private void makeRoom() {
        if (size == slots.length) {
            resize(capacityFor(size + 1));
        }
    }

    private void shrink() {
        if (slots.length > SMALLEST && size <= slots.length / 4) {
            resize(capacityFor(size * 2));
        }
    }

    private void resize(int capacity) {
        Object[] next = new Object[capacity];
        copy(0, size, next, 0);
        slots = next;
        first = 0;
    }
}
