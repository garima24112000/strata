package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The event loop's wake-up protocol (ADR-001, section 3), checked on every interleaving.
 *
 * <p>The loop's real {@link LoopWakeups#await} runs on this thread with a fake selector. Its named
 * points ("selected", "cleared", "drained") and the fake select are where producer steps run: each
 * interleaving is one order of the loop's steps (select, clear, drain, serve; two turns) with every
 * producer's steps (record the work, enqueue, request the wakeup). A select with no wakeup pending
 * sleeps: then only producers can move, until one wakes it; if none is left to do so, the loop
 * sleeps forever. Every interleaving must end with all work served and the loop not asleep with
 * work waiting.
 */
@Tag("layer-independent")
class LoopWakeupsTest {

    /** One step of the loop or of a producer. */
    private enum Step { SELECT, CLEAR, DRAIN, SERVE, WORK, ENQUEUE, WAKE, TASK }

    private static final List<Step> LOOP_TURN = List.of(Step.SELECT, Step.CLEAR, Step.DRAIN, Step.SERVE);

    /** An interleaving needs a step the loop cannot take: asleep, it cannot move until woken. */
    private static final class Impossible extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Impossible() {
            super(null, null, false, false);
        }
    }

    private static final class Conn implements LoopWakeups.Ready {
        final AtomicBoolean queued = new AtomicBoolean();
        int work;
        int seen;

        @Override
        public AtomicBoolean queued() {
            return queued;
        }
    }

    /** One run of one interleaving. */
    private static final class Run implements LoopWakeups.Sleeper {
        final List<Object[]> steps; // {Step, producer index}
        final LoopWakeups wakeups = new LoopWakeups(this);
        final Conn conn = new Conn();
        final boolean[] added = new boolean[2];
        int next;
        boolean wakeup;
        int tasksPosted;
        int tasksRun;
        String trace = "";

        Run(List<Object[]> steps) {
            this.steps = steps;
            wakeups.interleaving = point -> {
                switch (point) {
                    case "selected" -> loopStep(Step.CLEAR);
                    case "cleared" -> loopStep(Step.DRAIN);
                    case "drained" -> loopStep(Step.SERVE);
                    default -> fail("unknown point " + point);
                }
            };
        }

        /** Runs the producer steps due before the loop's next step, then takes that step. */
        void loopStep(Step expected) {
            runProducers();
            if (next < steps.size()) {
                assertEquals(expected, steps.get(next)[0], trace);
                next++;
                trace += expected + " ";
            }
        }

        void runProducers() {
            while (next < steps.size() && steps.get(next)[0] != Step.SELECT && steps.get(next)[0] != Step.CLEAR
                    && steps.get(next)[0] != Step.DRAIN && steps.get(next)[0] != Step.SERVE) {
                produce();
            }
        }

        void produce() {
            Object[] s = steps.get(next++);
            int p = (Integer) s[1];
            trace += s[0] + "" + p + " ";
            switch ((Step) s[0]) {
                case WORK -> conn.work++;
                case ENQUEUE -> added[p] = wakeups.enqueue(conn);
                case TASK -> {
                    tasksPosted++;
                    wakeups.enqueueTask(() -> tasksRun++);
                    added[p] = true;
                }
                case WAKE -> {
                    if (added[p]) {
                        wakeups.requestWakeup();
                    }
                }
                default -> fail("not a producer step: " + s[0]);
            }
        }

        @Override
        public void select(long millis) {
            assertEquals(-1, millis, "no stall deadline: no timeout");
            runProducers(); // the steps due before this select
            if (next < steps.size()) {
                assertEquals(Step.SELECT, steps.get(next)[0], trace);
                next++;
                trace += "SELECT ";
            }
            // Asleep until a wakeup: only producer steps can run meanwhile.
            while (!wakeup) {
                boolean producerNext = next < steps.size() && ((Step) steps.get(next)[0]).ordinal() >= Step.WORK.ordinal();
                if (producerNext) {
                    produce();
                } else if (producerStepLeft()) {
                    // The loop's step comes next, but it sleeps: the same steps in an order where that
                    // producer step runs now are another interleaving, checked on its own.
                    throw new Impossible();
                } else {
                    sleptForever = true; // nothing left that could wake it
                    throw new Impossible();
                }
            }
            wakeup = false; // consumed by this select
        }

        boolean sleptForever;

        boolean producerStepLeft() {
            for (int i = next; i < steps.size(); i++) {
                if (((Step) steps.get(i)[0]).ordinal() >= Step.WORK.ordinal()) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void wakeup() {
            wakeup = true;
        }

        /** One turn of the loop: await, then run the tasks and serve the connections it drained. */
        void turn() throws Exception {
            List<Runnable> tasks = new ArrayList<>();
            List<LoopWakeups.Ready> ready = new ArrayList<>();
            wakeups.await(LoopWakeups.NO_DEADLINE, tasks, ready);
            tasks.forEach(Runnable::run);
            for (LoopWakeups.Ready r : ready) {
                Conn c = (Conn) r;
                c.seen = c.work;
            }
        }
    }

    @Test
    void twoSignalsForOneConnectionAreNeverLost() throws Exception {
        int checked = everyInterleaving(new Step[][] {
            {Step.WORK, Step.ENQUEUE, Step.WAKE},
            {Step.WORK, Step.ENQUEUE, Step.WAKE},
        });
        assertEquals(60_060, checked + impossible, "14! / (8! 3! 3!) interleavings, each checked or impossible");
        assertTrue(checked > 100, "interleavings the loop can follow: " + checked); // 368 when written
    }

    @Test
    void aSignalAndATaskAreNeverLost() throws Exception {
        int checked = everyInterleaving(new Step[][] {
            {Step.WORK, Step.ENQUEUE, Step.WAKE},
            {Step.TASK, Step.WAKE},
        });
        assertTrue(checked > 100, "interleavings checked: " + checked);
    }

    private int impossible;

    /**
     * Runs every merge of two loop turns with the producers' step sequences. A merge the loop cannot
     * follow (a loop step while it sleeps) is counted as impossible, unless it ends with the loop
     * asleep and work waiting: that is a lost wake-up. After the merge the loop takes more turns
     * while it is woken; it must serve everything.
     */
    private int everyInterleaving(Step[][] producers) throws Exception {
        List<Step> loop = new ArrayList<>();
        loop.addAll(LOOP_TURN);
        loop.addAll(LOOP_TURN);
        List<List<Object[]>> merges = new ArrayList<>();
        merge(loop, 0, producers, new int[producers.length], new ArrayList<>(), merges);
        int checked = 0;
        impossible = 0;
        for (List<Object[]> m : merges) {
            Run run = new Run(m);
            try {
                run.turn();
                run.turn();
            } catch (Impossible e) {
                if (run.sleptForever && pending(run)) {
                    fail("lost wake-up: the loop sleeps with work waiting after " + run.trace);
                }
                if (!run.sleptForever) {
                    impossible++;
                    continue;
                }
            }
            run.runProducers(); // steps after the loop's last one
            // The producers are done. While a wakeup is pending the loop takes another turn.
            for (int extra = 0; extra < 3 && pending(run); extra++) {
                if (!run.wakeup) {
                    fail("lost wake-up: work waits, and nothing will wake the loop, after " + run.trace);
                }
                run.turn();
            }
            assertEquals(run.conn.work, run.conn.seen, "every signalled piece of work is served: " + run.trace);
            assertEquals(run.tasksPosted, run.tasksRun, "every task runs: " + run.trace);
            checked++;
        }
        return checked;
    }

    private static boolean pending(Run run) {
        return run.conn.seen != run.conn.work || run.tasksRun != run.tasksPosted;
    }

    private static void merge(List<Step> loop, int li, Step[][] producers, int[] pi, List<Object[]> current,
            List<List<Object[]>> out) {
        boolean any = false;
        if (li < loop.size()) {
            any = true;
            current.add(new Object[] {loop.get(li), -1});
            merge(loop, li + 1, producers, pi, current, out);
            current.remove(current.size() - 1);
        }
        for (int p = 0; p < producers.length; p++) {
            if (pi[p] < producers[p].length) {
                any = true;
                current.add(new Object[] {producers[p][pi[p]], p});
                pi[p]++;
                merge(loop, li, producers, pi, current, out);
                pi[p]--;
                current.remove(current.size() - 1);
            }
        }
        if (!any) {
            out.add(List.copyOf(current));
        }
    }

    // ---- the select timeout (ADR-001, section 2)

    @Test
    void selectTimeoutIsRoundedUpAndNeverZero() {
        assertEquals(-1, LoopWakeups.selectMillis(LoopWakeups.NO_DEADLINE), "no deadline: no timeout");
        assertEquals(0, LoopWakeups.selectMillis(0), "a deadline that has passed: select now");
        assertEquals(0, LoopWakeups.selectMillis(-5_000_000));
        assertEquals(1, LoopWakeups.selectMillis(1), "1 ns away: 1 ms, not 0 (which waits forever)");
        assertEquals(1, LoopWakeups.selectMillis(300_000), "0.3 ms away");
        assertEquals(1, LoopWakeups.selectMillis(999_999));
        assertEquals(1, LoopWakeups.selectMillis(1_000_000));
        assertEquals(2, LoopWakeups.selectMillis(1_000_001));
        assertEquals(60_000, LoopWakeups.selectMillis(60_000_000_000L));
        assertEquals(Long.MAX_VALUE / 1_000_000 + 1, LoopWakeups.selectMillis(Long.MAX_VALUE - 1), "no overflow");
    }

    @Test
    void aDeadlineLessThanOneMillisecondAwaySelectsForOneMillisecond() throws Exception {
        List<Long> timeouts = new ArrayList<>();
        LoopWakeups w = new LoopWakeups(new LoopWakeups.Sleeper() {
            @Override
            public void select(long millis) {
                timeouts.add(millis);
            }

            @Override
            public void wakeup() {
            }
        });
        w.await(400_000, new ArrayList<>(), new ArrayList<>());
        w.await(1, new ArrayList<>(), new ArrayList<>());
        w.await(0, new ArrayList<>(), new ArrayList<>());
        w.await(LoopWakeups.NO_DEADLINE, new ArrayList<>(), new ArrayList<>());
        assertEquals(List.of(1L, 1L, 0L, -1L), timeouts);
    }
}
