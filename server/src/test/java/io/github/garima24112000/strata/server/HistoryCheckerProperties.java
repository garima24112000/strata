package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import io.github.garima24112000.strata.server.HistoryChecker.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.lifecycle.AfterContainer;

/** The checker on random histories of the real server, with and without a failure. */
@net.jqwik.api.Tag("layer-independent")
class HistoryCheckerProperties {
    private static final int CLIENTS = 4;
    private static final AtomicInteger RIGHT = new AtomicInteger();
    private static final AtomicInteger WRONG = new AtomicInteger();

    /** A lookup in the versions of each key gives what a map of all keys, changed write by write, gives. */
    @Property(tries = 100)
    void theStateAtEverySeqIsRight(@ForAll long seed) throws Exception {
        List<Op> ops = new ArrayList<>();
        long failure = record(new Random(seed), ops);
        HistoryChecker checker = new HistoryChecker(State.EMPTY);
        assertTrue(checker.run(ops, failure));
        assertEquals(List.of(), checker.problems());
        State state = State.EMPTY;
        for (Op write : ops.stream().filter(op -> op.seq() != 0).sorted(Comparator.comparingLong(Op::seq)).toList()) {
            Op unanswered = new Op(write.client(), write.index(), write.command(), null, write.seq(), write.position(), write.time());
            state = HistoryChecker.checkPart(state, List.of(unanswered)).end();
            assertEquals("", state.difference(checker.stateAt(write.seq())));
            assertEquals(state.text(), checker.stateAt(write.seq()).text());
        }
        assertEquals(state.seq(), checker.lastSeq());
    }

    /** Whatever a history says, the checker answers; and most changes are noticed. */
    @Property(tries = 100)
    void aChangedHistoryGivesProblemsAndNoException(@ForAll long seed) throws Exception {
        Random random = new Random(seed);
        List<Op> ops = new ArrayList<>();
        long failure = record(random, ops);
        assertEquals(List.of(), HistoryChecker.check(ops, failure));
        RIGHT.incrementAndGet();
        for (int i = 0; i < 20; i++) {
            WRONG.addAndGet(HistoryChecker.check(change(random, ops), failure).isEmpty() ? 0 : 1);
        }
    }

    @AfterContainer
    static void changesWereNoticed() {
        System.out.println("history checker: " + RIGHT + " right histories, " + WRONG + " of " + 20 * RIGHT.get() + " changed ones were wrong");
        assertTrue(WRONG.get() >= RIGHT.get() * 5);
    }

    /** A run of the server with commits at random moments; returns the failure point, or 0. */
    private static long record(Random random, List<Op> ops) throws Exception {
        Map<Long, List<Reply>> replies = new ConcurrentHashMap<>();
        try (TestServer t = new TestServer(ServerConfig.defaults(), ControllableCommitStage.paused(),
                (id, command, reply) -> replies.computeIfAbsent(id, x -> new ArrayList<>()).add(reply), ServerConfig.Layer.EVENT_LOOP)) {
            t.clock.freeze();
            t.clock.tickPerReading(true);
            List<RespClient> clients = new ArrayList<>();
            List<List<String[]>> sent = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                RespClient c = t.client();
                c.send("PING"); // connected in this order, so the connection ids are in this order too
                c.read();
                clients.add(c);
                sent.add(new ArrayList<>());
            }
            int commands = 20 + random.nextInt(200);
            int failAt = random.nextBoolean() ? random.nextInt(commands) : -1;
            for (int i = 0; i < commands; i++) {
                int client = random.nextInt(CLIENTS);
                String[] command = ParallelClientsTest.randomCommand(random, client, sent.get(client).size());
                sent.get(client).add(command);
                clients.get(client).send(command);
                long reported = t.stage.highestReported();
                long submitted = t.stage.highestSubmitted();
                if (t.stage.failedFrom() == 0 && submitted > reported && (i == failAt || random.nextInt(4) == 0)) {
                    if (failAt >= 0 && i >= failAt) {
                        t.stage.failAt(submitted);
                    }
                    t.stage.releaseThrough(submitted);
                }
            }
            t.stage.awaitSubmitted(t.stage.highestSubmitted(), Duration.ofSeconds(1));
            if (t.stage.failedFrom() == 0) {
                t.stage.resume();
            }
            List<Long> ids = replies.keySet().stream().sorted().toList();
            for (int client = 0; client < CLIENTS; client++) {
                for (int i = 0; i < sent.get(client).size(); i++) {
                    RespValue received = clients.get(client).read();
                    Reply reply = replies.get(ids.get(client)).get(i + 1);
                    Command command = CommandCodec.decode(ArrayValue.of(
                            Stream.of(sent.get(client).get(i)).map(a -> (RespValue) BulkString.ofAscii(a)).toList()));
                    ops.add(new Op(client, i, command, HistoryChecker.toResult(received), reply.seq(), reply.position(), reply.time()));
                }
            }
            return t.stage.failedFrom();
        }
    }

    /** One or two commands with something of another one, or a number that is a little off, or left out. */
    private static List<Op> change(Random random, List<Op> ops) {
        List<Op> changed = new ArrayList<>(ops);
        for (int n = 1 + random.nextInt(2); n > 0; n--) {
            int at = random.nextInt(changed.size());
            Op op = changed.get(at);
            Op other = changed.get(random.nextInt(changed.size()));
            long off = random.nextInt(7) - 3;
            switch (random.nextInt(7)) {
                case 0 -> changed.set(at, new Op(op.client(), op.index(), op.command(), other.received(), op.seq(), op.position(), op.time()));
                case 1 -> changed.set(at, new Op(op.client(), op.index(), other.command(), op.received(), op.seq(), op.position(), op.time()));
                case 2 -> changed.set(at, new Op(op.client(), op.index(), op.command(), op.received(), op.seq(),
                        Math.max(0, op.position() + off), op.time()));
                case 3 -> changed.set(at, new Op(op.client(), op.index(), op.command(), op.received(), op.seq(), op.position(),
                        op.time() + 20 * off));
                case 4 -> changed.set(at, new Op(op.client(), op.index(), op.command(), op.received(), other.seq(), other.position(), op.time()));
                case 5 -> changed.set(at, new Op(op.client(), op.index(), op.command(), null, op.seq(), op.position(), op.time()));
                default -> changed.remove(at);
            }
            if (changed.isEmpty()) {
                return changed;
            }
        }
        return changed;
    }
}
