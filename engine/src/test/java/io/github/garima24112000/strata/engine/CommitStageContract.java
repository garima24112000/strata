package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;

/**
 * The contract every commit stage meets (ADR-003, section 8). Each implementation has a subclass;
 * Section 6 adds one for the WAL. Items 1, 2, 4 and 5 here; item 3 (failure) in {@link
 * FailingCommitStageContract}, for stages that can fail on demand.
 */
abstract class CommitStageContract {
    static final Duration LIMIT = Duration.ofSeconds(10);
    static final int RECORDS = 5_000;

    /** A new, unstarted stage. */
    abstract CommitStage newStage();

    /** Makes the stage hold everything submitted from now on, if it can; otherwise does nothing. */
    void hold(CommitStage stage) {
    }

    /** Lets a held stage commit everything. */
    void releaseAll(CommitStage stage) {
    }

    static CommitRecord record(long seq) {
        return new CommitRecord(seq, seq, List.of(new Effect.Put(Key.of(new byte[] {(byte) seq}), new byte[] {1}, Expiry.NONE)), 2);
    }

    /** Records every report, checking items 1 and 2 as they arrive. */
    static final class Recorder implements CommitListener {
        final ReentrantLock lock = new ReentrantLock();
        final Condition changed = lock.newCondition();
        final AtomicLong highestSubmitted = new AtomicLong();
        final List<String> reports = new ArrayList<>();
        final List<String> problems = new ArrayList<>();
        final List<Thread> threads = new ArrayList<>();
        long lastCommitted;
        long failedFrom;

        @Override
        public void committedThrough(long seq) {
            lock.lock();
            try {
                threads.add(Thread.currentThread());
                reports.add("committed " + seq);
                if (seq <= lastCommitted) {
                    problems.add("committed through " + seq + " after " + lastCommitted);
                }
                if (seq > highestSubmitted.get()) {
                    problems.add("committed through " + seq + " but only " + highestSubmitted.get() + " submitted");
                }
                if (failedFrom != 0) {
                    problems.add("committed through " + seq + " after failing from " + failedFrom);
                }
                lastCommitted = Math.max(lastCommitted, seq);
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void failedFrom(long seq, Throwable cause) {
            lock.lock();
            try {
                threads.add(Thread.currentThread());
                reports.add("failed " + seq);
                if (failedFrom != 0) {
                    problems.add("a second failure, from " + seq);
                }
                if (seq != lastCommitted + 1) {
                    problems.add("failed from " + seq + " but last committed " + lastCommitted);
                }
                failedFrom = seq;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        void awaitCommitted(long seq) throws InterruptedException {
            long remaining = LIMIT.toNanos();
            lock.lock();
            try {
                while (lastCommitted < seq) {
                    if (remaining <= 0) {
                        throw new AssertionError("not committed through " + seq + " within " + LIMIT + "; reports " + reports);
                    }
                    remaining = changed.awaitNanos(remaining);
                }
            } finally {
                lock.unlock();
            }
        }

        List<String> problems() {
            lock.lock();
            try {
                return List.copyOf(problems);
            } finally {
                lock.unlock();
            }
        }
    }

    /** Submits records 1..n from one "executor" thread, updating highestSubmitted before each. */
    static Thread submitFrom(CommitStage stage, Recorder recorder, int n) {
        Thread t = Thread.ofPlatform().name("contract-submitter").start(() -> {
            for (long s = 1; s <= n; s++) {
                recorder.highestSubmitted.set(s);
                stage.submit(record(s));
            }
        });
        return t;
    }

    @Test
    void reportsIncreaseNeverPassWhatWasSubmittedAndEventuallyCoverEverything() throws Exception {
        CommitStage stage = newStage();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            Thread submitter = submitFrom(stage, recorder, RECORDS);
            assertTrue(submitter.join(LIMIT), "submitting did not finish");
            releaseAll(stage);
            recorder.awaitCommitted(RECORDS);
            assertEquals(List.of(), recorder.problems());
        } finally {
            stage.close();
        }
    }

    @Test
    void submitNeverBlocksAndNeverCallsTheListenerOnTheCallersThread() throws Exception {
        CommitStage stage = newStage();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        try {
            hold(stage);
            CountDownLatch done = new CountDownLatch(1);
            Thread submitter = Thread.ofPlatform().name("contract-submitter").start(() -> {
                for (long s = 1; s <= RECORDS; s++) {
                    recorder.highestSubmitted.set(s);
                    stage.submit(record(s));
                }
                done.countDown();
            });
            assertTrue(done.await(LIMIT.toMillis(), TimeUnit.MILLISECONDS), "submit blocked while the stage was holding commits");
            releaseAll(stage);
            recorder.awaitCommitted(RECORDS);
            recorder.lock.lock();
            try {
                assertTrue(recorder.threads.stream().noneMatch(t -> t == submitter), "the listener was called on the submitting thread");
            } finally {
                recorder.lock.unlock();
            }
            assertEquals(List.of(), recorder.problems());
        } finally {
            stage.close();
        }
    }

    @Test
    void closeReportsEverythingSubmitted() throws Exception {
        CommitStage stage = newStage();
        Recorder recorder = new Recorder();
        stage.start(recorder);
        Thread submitter = submitFrom(stage, recorder, 100);
        assertTrue(submitter.join(LIMIT));
        stage.close();
        recorder.lock.lock();
        try {
            assertTrue(recorder.lastCommitted == 100 || recorder.failedFrom != 0,
                    "close must commit or fail what was submitted; reports " + recorder.reports);
        } finally {
            recorder.lock.unlock();
        }
        assertEquals(List.of(), recorder.problems());
    }
}
