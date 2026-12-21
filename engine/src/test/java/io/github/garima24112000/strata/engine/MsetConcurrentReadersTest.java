package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.mget;
import static io.github.garima24112000.strata.engine.Cmd.mset;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 7: concurrent readers never see half of an {@code MSET}. Sessions interleave
 * {@code MSET}s of whole key groups (2 to 10 keys, every value the {@code MSET}'s own id) with
 * {@code MGET}s of a group's keys in any order, while commits are released at random and the stage
 * fails once at a random point. Every {@code MGET} reply must hold one id for all its keys (or nil
 * for all, before the group's first write), or be the failure's {@code -UNCERTAIN}. Counted in steps,
 * never real time; a new seed each run, printed on failure.
 */
class MsetConcurrentReadersTest {
    private static final int SESSIONS = 8;
    private static final int GROUPS = 4;
    private static final int STEPS = 4_000;

    @Test
    void everyMgetSeesOneMsetOrIsUncertain() {
        long seed = new Random().nextLong();
        Random random = new Random(seed);
        String context = "seed " + seed;
        List<List<String>> groups = new ArrayList<>();
        for (int g = 0; g < GROUPS; g++) {
            int size = 2 + random.nextInt(9);
            List<String> keys = new ArrayList<>();
            for (int k = 0; k < size; k++) {
                keys.add("g" + g + ":" + k);
            }
            groups.add(keys);
        }
        int failAtStep = STEPS / 4 + random.nextInt(STEPS / 2);
        try (Harness h = new Harness()) {
            List<Client> sessions = new ArrayList<>();
            for (int i = 0; i < SESSIONS; i++) {
                sessions.add(h.client());
            }
            List<List<Command>> sent = new ArrayList<>();
            for (int i = 0; i < SESSIONS; i++) {
                sent.add(new ArrayList<>());
            }
            long nextId = 1;
            for (int step = 0; step < STEPS; step++) {
                if (step == failAtStep) {
                    h.sync();
                    long reported = h.stage.highestReported();
                    long submitted = h.stage.highestSubmitted();
                    if (submitted > reported) {
                        h.stage.failAt(reported + 1 + random.nextInt((int) (submitted - reported)));
                    } else {
                        h.stage.failNow();
                    }
                }
                int s = random.nextInt(SESSIONS);
                List<String> group = groups.get(random.nextInt(GROUPS));
                Command c;
                if (random.nextBoolean()) {
                    String id = "id" + nextId++;
                    String[] kv = new String[group.size() * 2];
                    for (int k = 0; k < group.size(); k++) {
                        kv[2 * k] = group.get(k);
                        kv[2 * k + 1] = id;
                    }
                    c = mset(kv);
                } else {
                    List<String> keys = new ArrayList<>(group);
                    java.util.Collections.shuffle(keys, random);
                    if (random.nextInt(4) == 0) {
                        keys.add(keys.get(0)); // a key named twice
                    }
                    c = mget(keys.toArray(String[]::new));
                }
                sessions.get(s).send(c);
                sent.get(s).add(c);
                if (random.nextInt(8) == 0) {
                    h.sync();
                    long reported = h.stage.highestReported();
                    long submitted = h.stage.highestSubmitted();
                    if (submitted > reported) {
                        h.stage.releaseThrough(reported + 1 + random.nextInt((int) (submitted - reported)));
                    }
                }
            }
            h.sync();
            h.stage.releaseAll();
            h.sync();
            long f = h.failurePoint();
            assertTrue(f > 0, context + ": the stage failed once");
            Result uncertainWrite = Cmd.uncertainWrite(f);
            Result uncertainRead = Cmd.uncertainDependent(f);
            Result readOnly = Cmd.readOnly(f);
            int mgets = 0;
            int uncertainMgets = 0;
            for (int i = 0; i < SESSIONS; i++) {
                List<Reply> replies = sessions.get(i).replies();
                assertEquals(sent.get(i).size(), replies.size(), context + ": every command answered");
                for (int j = 0; j < replies.size(); j++) {
                    Command c = sent.get(i).get(j);
                    Result r = replies.get(j).result();
                    if (c instanceof Command.Mset) {
                        if (!r.equals(Result.OK) && !r.equals(uncertainWrite) && !r.equals(readOnly)) {
                            fail(context + ": MSET replied " + r);
                        }
                        continue;
                    }
                    mgets++;
                    if (r.equals(uncertainRead)) {
                        uncertainMgets++;
                        continue;
                    }
                    if (!(r instanceof Result.Array a)) {
                        fail(context + ": MGET replied " + r);
                        return;
                    }
                    Set<String> ids = new HashSet<>();
                    for (byte[] v : a.values()) {
                        ids.add(v == null ? "nil" : new String(v, StandardCharsets.UTF_8));
                    }
                    if (ids.size() != 1) {
                        fail(context + ": session " + i + ", command " + j + " " + c + " saw more than one MSET: " + ids);
                    }
                }
            }
            assertTrue(mgets > STEPS / 4, context + ": MGETs checked: " + mgets);
            System.out.println("MsetConcurrentReadersTest: " + context + ", failed from " + f + ", " + mgets
                    + " MGETs (" + uncertainMgets + " uncertain)");
        }
    }
}
