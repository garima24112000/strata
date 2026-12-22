package io.github.garima24112000.strata.engine;

/**
 * A list with pending writes (ADR-010, section 2): the resulting header, and the pending pushes as
 * runs around a window of the committed list. It never copies the committed elements.
 *
 * <pre>
 * head                 low                  high                 tail
 *  | left runs         | window: committed  | right runs         |
 *  | (newest first)    | [low, high)        | (oldest first)     |
 * </pre>
 *
 * An index in a run is read from the run, even if the committed list still holds an older element at
 * the same index: a pop and a push can reuse an index, and the newest write wins (L-6). The window is
 * empty when the list was created by a pending write: nothing committed shows through another
 * generation. Executor thread only.
 */
final class PendingList {

    /** One push command's elements at indexes [first + from, first + to); popped ones are left out. */
    private static final class Run {
        final long seq;
        final long first;
        final byte[][] elements;
        int from;
        int to;

        Run(long seq, long first, byte[][] elements) {
            this.seq = seq;
            this.first = first;
            this.elements = elements;
            this.to = elements.length;
        }

        long low() {
            return first + from;
        }

        long high() {
            return first + to;
        }

        /** Copies this run's part of [from, to) to its place in {@code out}, whose first element is index {@code from}. */
        void copy(long wantedFrom, long wantedTo, byte[][] out) {
            long a = Math.max(wantedFrom, low());
            long b = Math.min(wantedTo, high());
            if (a < b) {
                System.arraycopy(elements, (int) (a - first), out, (int) (a - wantedFrom), (int) (b - a));
            }
        }
    }

    private final long generation;
    private long at;
    private long head;
    private long tail;
    private long low;
    private long high;
    private final Ring<Run> left = new Ring<>();
    private final Ring<Run> right = new Ring<>();

    /** A list created by the pending write with seq {@code generation}. */
    PendingList(long generation) {
        this.generation = generation;
        this.at = Expiry.NONE;
    }

    /** The committed list as it is now, about to get its first pending write. */
    PendingList(ListHeader committed) {
        this.generation = committed.generation();
        this.at = committed.at();
        this.head = this.low = committed.head();
        this.tail = this.high = committed.tail();
    }

    long generation() {
        return generation;
    }

    ListHeader header() {
        return new ListHeader(generation, head, tail, at);
    }

    /** The effect of the pending write {@code seq}: a push, a pop, or a new expiry. */
    void apply(long seq, Effect.ListWrite w) {
        ListHeader h = w.header();
        int n = w.elements().length;
        if (n > 0) {
            if (w.first() + n == head) {
                left.addFirst(new Run(seq, w.first(), w.elements()));
                head = w.first();
            } else if (w.first() == tail) {
                right.addLast(new Run(seq, w.first(), w.elements()));
                tail += n;
            } else {
                throw new IllegalStateException("a push at index " + w.first() + " does not touch [" + head + ", " + tail + ")");
            }
        }
        dropBelow(h.head());
        dropFrom(h.tail());
        at = h.at();
        if (head != h.head() || tail != h.tail()) {
            throw new IllegalStateException("the pending list is [" + head + ", " + tail + ") but its header says ["
                    + h.head() + ", " + h.tail() + ")");
        }
    }

    /** Pops at the left: left runs first, then the window, then right runs from the inside. */
    private void dropBelow(long newHead) {
        while (head < newHead) {
            if (!left.isEmpty()) {
                Run r = left.first();
                head = Math.min(newHead, r.high());
                r.from = (int) (head - r.first);
                if (r.from == r.to) {
                    left.removeFirst();
                }
            } else if (low < high) {
                head = low = Math.min(newHead, high);
            } else {
                Run r = right.first();
                head = low = high = Math.min(newHead, r.high());
                r.from = (int) (head - r.first);
                if (r.from == r.to) {
                    right.removeFirst();
                }
            }
        }
    }

    /** Pops at the right: the mirror image of {@link #dropBelow}. */
    private void dropFrom(long newTail) {
        while (tail > newTail) {
            if (!right.isEmpty()) {
                Run r = right.last();
                tail = Math.max(newTail, r.low());
                r.to = (int) (tail - r.first);
                if (r.from == r.to) {
                    right.removeLast();
                }
            } else if (low < high) {
                tail = high = Math.max(newTail, low);
            } else {
                Run r = left.last();
                tail = low = high = Math.max(newTail, r.low());
                r.to = (int) (tail - r.first);
                if (r.from == r.to) {
                    left.removeLast();
                }
            }
        }
    }

    /**
     * The write {@code seq} is now in committed state: its run, if any of it is left, is read from
     * there. Writes commit in seq order, so the run is the innermost one on its side.
     */
    void committed(long seq) {
        if (!left.isEmpty() && left.last().seq == seq) {
            low = left.last().low();
            left.removeLast();
        } else if (!right.isEmpty() && right.first().seq == seq) {
            high = right.first().high();
            right.removeFirst();
        }
    }

    /** The elements at indexes [from, to), the window's from {@code committed}. */
    byte[][] copy(Key key, long from, long to, CommittedStore committed) {
        byte[][] out = new byte[Math.toIntExact(to - from)][];
        copyRuns(left, from, to, out);
        long a = Math.max(from, low);
        long b = Math.min(to, high);
        if (a < b) {
            committed.range(key, generation, a, b, out, (int) (a - from));
        }
        copyRuns(right, from, to, out);
        return out;
    }

    /** Runs are in index order on both sides: a binary search finds the first one that reaches {@code from}. */
    private static void copyRuns(Ring<Run> runs, long from, long to, byte[][] out) {
        int lo = 0;
        int hi = runs.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (runs.get(mid).high() > from) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        for (int i = lo; i < runs.size() && runs.get(i).low() < to; i++) {
            runs.get(i).copy(from, to, out);
        }
    }
}
