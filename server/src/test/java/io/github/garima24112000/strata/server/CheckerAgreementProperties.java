package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.ControllableCommitStage;
import io.github.garima24112000.strata.engine.Reply;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.lifecycle.AfterProperty;
import org.junit.jupiter.api.Tag;

/**
 * The checker that keeps versions for each key and the one with a map of all keys for each write find the same problems, word for word, in
 * random histories of the real server: right ones, with and without a failure, and ones in which something was changed.
 */
@net.jqwik.api.Tag("layer-independent")
@Tag("layer-independent")
class CheckerAgreementProperties {
    private static final int CLIENTS = 4;
    private static final AtomicInteger RIGHT = new AtomicInteger();
    private static final AtomicInteger WRONG = new AtomicInteger();

    @Property(tries = 200)
    void bothCheckersFindTheSame(@ForAll long seed) throws Exception {
        Random random = new Random(seed);
        List<Op> ops = new ArrayList<>();
        long failure = record(random, ops);
        assertEquals(List.of(), HistoryChecker.check(ops, failure));
        assertEquals(List.of(), WholeMapChecker.check(ops, failure));
        RIGHT.incrementAndGet();
        for (int i = 0; i < 20; i++) {
            List<Op> changed = change(random, ops);
            List<String> found = HistoryChecker.check(changed, failure);
            if (changed.stream().anyMatch(op -> op.seq() != 0 && !op.command().writeClass())) {
                assertEquals(1, found.stream().filter(p -> p.contains("never writes")).count()); // the old one threw an exception
            } else {
                assertEquals(WholeMapChecker.check(changed, failure), found);
            }
            WRONG.addAndGet(found.isEmpty() ? 0 : 1);
        }
    }

    @AfterProperty
    void bothKindsWereSeen() {
        System.out.println("checkers agree: " + RIGHT + " right histories, " + WRONG + " wrong ones");
        assertEquals(true, WRONG.get() > RIGHT.get() * 5);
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
