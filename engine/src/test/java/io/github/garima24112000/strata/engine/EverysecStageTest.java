package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.RecordingDisk.Kind;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.IdentityHashMap;
import java.util.Map;

/** The commit stages' contract for the log at the level {@code everysec}, where a write is what a report waits for. */
class EverysecStageTest extends CommitStageContract {
    private final Map<CommitStage, LogOnTestDisk> logs = new IdentityHashMap<>();

    @Override
    CommitStage newStage() {
        try {
            LogOnTestDisk log = LogOnTestDisk.create(LogLevel.EVERYSEC);
            logs.put(log.log.stage(), log);
            return log.log.stage();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    void hold(CommitStage stage) {
        logs.get(stage).gate.hold(Kind.WRITE);
    }

    @Override
    void releaseAll(CommitStage stage) {
        logs.get(stage).release();
    }
}
