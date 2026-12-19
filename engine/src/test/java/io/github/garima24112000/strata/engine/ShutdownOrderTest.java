package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * ADR-002, section 6: the executor keeps processing commit reports while the commit stage is
 * closed, and stops only when nothing is pending and no reply is held. {@link CommandExecutor#close}
 * does all of it, so a caller cannot close the two in the wrong order.
 */
class ShutdownOrderTest {
    private static final int WRITES = 4_000;

    @Test
    void closeReleasesEveryHeldReplyWhenCommitsAreDelayed() throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        ControllableCommitStage stage = ControllableCommitStage.running();
        stage.delay(Duration.ofMillis(1));
        CommandExecutor executor = new CommandExecutor(stage, fatals::add);
        executor.start();
        Client client = new Client(executor);
        for (int i = 0; i < WRITES; i++) {
            client.send(set("k" + i, "v" + i));
        }

        executor.close();

        List<Result> results = client.results();
        assertEquals(WRITES, results.size(), "every reply is released before close() returns");
        assertTrue(results.stream().allMatch(Result.OK::equals), "every write committed");
        assertEquals(WRITES, stage.highestReported());
        assertEquals(List.of(), fatals);
    }

    @Test
    void closeWithAPausedStageFailsTheHeldWritesAndReleasesTheirErrors() throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        ControllableCommitStage stage = ControllableCommitStage.paused();
        CommandExecutor executor = new CommandExecutor(stage, fatals::add);
        executor.start();
        Client client = new Client(executor);
        client.send(set("a", "1"), set("b", "2"));
        assertTrue(stage.awaitSubmitted(2, Harness.LIMIT));
        stage.releaseThrough(1);

        executor.close();

        assertEquals(List.of(Result.OK, Cmd.uncertainWrite(2)), client.results(),
                "the paused stage fails what it holds when closed, and the error is released");
        assertEquals(List.of(), fatals);
    }

    @Test
    void aStageThatClosesWithAWriteUnreportedStopsTheExecutorAsFatal() throws Exception {
        List<Throwable> fatals = new CopyOnWriteArrayList<>();
        ManualCommitStage stage = new ManualCommitStage(); // close() reports nothing
        CommandExecutor executor = new CommandExecutor(stage, fatals::add);
        executor.start();
        Client client = new Client(executor);
        client.send(set("a", "1"));

        executor.close();

        Throwable cause = executor.fatalError().getNow(null);
        assertInstanceOf(CommandExecutor.ContractViolation.class, cause, "the final check stops the server");
        assertTrue(cause.getMessage().contains("neither committed nor failed"), cause.getMessage());
        assertEquals(List.of(cause), fatals);
        assertEquals(List.of(), client.results(), "the held reply is never released as a success");
    }
}
