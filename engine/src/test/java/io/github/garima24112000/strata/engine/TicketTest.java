package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.del;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.ping;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The engine's side of credit accounting (ADR-002, section 4): for every path a command can take,
 * its ticket gets the calls it needs, in order, exactly once.
 */
class TicketTest {
    /** The fixed charge of a write to one key, on top of its key and value bytes. */
    private static final long CHARGE = WriteCharge.PER_WRITE + WriteCharge.PER_KEY;

    /** Records every call; "executed" carries the staged bytes, as "executed:N". */
    static class RecordingTicket implements Ticket {
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void taken() {
            events.add("taken");
        }

        @Override
        public void executed(Result result, long stagedBytes) {
            events.add("executed:" + stagedBytes);
        }

        @Override
        public void settled() {
            events.add("settled");
        }

        @Override
        public void released() {
            events.add("released");
        }

        @Override
        public void abandoned() {
            events.add("abandoned");
        }

        /** The staged bytes reported at "executed". */
        long stagedBytes() {
            return events.stream().filter(e -> e.startsWith("executed:")).mapToLong(e -> Long.parseLong(e.substring(9)))
                    .findFirst().orElseThrow();
        }
    }

    private static RecordingTicket send(Harness h, Client c, Command command) {
        RecordingTicket t = new RecordingTicket();
        h.executor.submit(c.session, command, t);
        return t;
    }

    @Test
    void aCommandWithoutAWriteIsTakenExecutedAndReleased() {
        try (Harness h = new Harness()) {
            h.commitInitial("k", "v", 1);
            Client c = h.client();
            RecordingTicket ping = send(h, c, ping());
            RecordingTicket read = send(h, c, get("k"));
            RecordingTicket noop = send(h, c, del("missing"));
            h.sync();
            assertEquals(List.of("taken", "executed:0", "released"), ping.events);
            assertEquals(List.of("taken", "executed:0", "released"), read.events);
            assertEquals(List.of("taken", "executed:0", "released"), noop.events, "a write that changes nothing gets no seq");
        }
    }

    @Test
    void aWriteIsSettledWhenItCommitsAndThenReleased() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            RecordingTicket write = send(h, c, set("k", "value"));
            RecordingTicket heldRead = send(h, c, get("k"));
            h.sync();
            assertEquals(List.of("taken", "executed:" + (CHARGE + 6)), write.events, "staged bytes: the fixed charge, key and value");
            assertEquals(List.of("taken", "executed:0"), heldRead.events, "held behind the write");

            h.stage.releaseAll();
            h.sync();
            assertEquals(List.of("taken", "executed:" + (CHARGE + 6), "settled", "released"), write.events);
            assertEquals(List.of("taken", "executed:0", "released"), heldRead.events);
        }
    }

    @Test
    void aFailureSettlesEveryDiscardedWriteAndReleasesItsError() {
        try (Harness h = new Harness()) {
            Client c = h.client();
            RecordingTicket first = send(h, c, set("a", "1"));
            RecordingTicket second = send(h, c, set("b", "2"));
            RecordingTicket dependent = send(h, c, get("b"));
            h.sync();
            h.stage.releaseThrough(1);
            h.stage.failNow();
            RecordingTicket rejected = send(h, c, set("c", "3"));
            h.sync();
            assertEquals(List.of("taken", "executed:" + (CHARGE + 2), "settled", "released"), first.events);
            assertEquals(List.of("taken", "executed:" + (CHARGE + 2), "settled", "released"), second.events, "discarded at the failure");
            assertEquals(List.of("taken", "executed:0", "released"), dependent.events);
            assertEquals(List.of("taken", "executed:0", "released"), rejected.events, "read-only rejection: no seq, no settle");
            assertEquals(List.of(Result.OK, Cmd.uncertainWrite(2), Cmd.uncertainDependent(2), Cmd.readOnly(2)), c.results());
        }
    }

    @Test
    void shutdownSettlesAndReleasesEverything() {
        ControllableCommitStage stage = ControllableCommitStage.running();
        stage.delay(Duration.ofMillis(1));
        Harness h = new Harness(stage);
        Client c = h.client();
        List<RecordingTicket> tickets = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            tickets.add(send(h, c, set("k" + (i % 7), "v" + i)));
            tickets.add(send(h, c, get("k" + (i % 7))));
        }
        h.close();
        for (int i = 0; i < tickets.size(); i++) {
            List<String> expected = i % 2 == 0 ? List.of("taken", "executed:" + (CHARGE + 2 + ("v" + i / 2).length()), "settled", "released")
                    : List.of("taken", "executed:0", "released");
            assertEquals(expected, tickets.get(i).events, "ticket " + i);
        }
        assertEquals(List.of(), h.fatals);
    }

    @Test
    void executorDeathAbandonsEveryUnfinishedTicket() throws Exception {
        ManualCommitStage stage = new ManualCommitStage();
        Harness h = new Harness(stage);
        Client c = h.client();
        RecordingTicket pending = send(h, c, set("k", "v"));
        RecordingTicket held = send(h, c, get("k"));
        // Hold the executor inside a call, so later submissions stay in the inbox.
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch letGo = new CountDownLatch(1);
        CompletableFuture<Boolean> blocker = h.executor.call(v -> {
            inCall.countDown();
            try {
                return letGo.await(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        });
        assertTrue(inCall.await(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS));
        RecordingTicket queued1 = send(h, c, ping());
        RecordingTicket queued2 = send(h, c, set("x", "y"));
        stage.listener.committedThrough(99); // past the last seq: a broken contract, read after the call
        letGo.countDown();
        assertTrue(blocker.get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS));

        Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        assertInstanceOf(CommandExecutor.ContractViolation.class, cause);
        assertEquals(List.of("taken", "executed:" + (CHARGE + 2), "abandoned"), pending.events);
        assertEquals(List.of("taken", "executed:0", "abandoned"), held.events);
        assertEquals(List.of("abandoned"), queued1.events, "taken from the inbox, then the control check threw");
        assertEquals(List.of("abandoned"), queued2.events, "still in the inbox");
        assertEquals(2, h.executor.abandonedSubmissions());
        h.close();
    }

    @Test
    void aThrowingCallbackLetsTheStepFinishThenStopsTheExecutor() throws Exception {
        try (Harness h = new Harness()) {
            Client c = h.client();
            RuntimeException boom = new RuntimeException("credit bug");
            RecordingTicket ok = new RecordingTicket();
            Ticket throwing = new RecordingTicket() {
                @Override
                public void settled() {
                    super.settled();
                    throw boom;
                }
            };
            h.executor.submit(c.session, set("a", "1"), throwing);
            h.executor.submit(c.session, set("b", "2"), ok);
            h.sync();

            h.stage.releaseAll(); // one report commits both; the first settle throws

            Throwable cause = h.executor.fatalError().get(Harness.LIMIT.toMillis(), TimeUnit.MILLISECONDS);
            assertSame(boom, cause.getCause(), "the executor stops with the callback's exception as the cause");
            assertEquals(List.of("taken", "executed:" + (CHARGE + 2), "settled", "released"), ok.events,
                    "the step that was running completed: the later write was settled and released too");
            assertEquals(List.of(Result.OK, Result.OK), c.results());
        }
    }
}
