package io.github.garima24112000.strata.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.storage.LogWriter;
import io.github.garima24112000.strata.storage.WriteAheadLog;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.statistics.Statistics;

/** The log gives back what was committed (ADR-004, sections 1 and 8). */
class ReplayProperties {
    static final String[] KEYS = {"a", "b", "c", ""};

    /** Every effect, whatever is in it, is the same after encoding and decoding. */
    @Property
    void encodingThenDecodingGivesTheSameEffects(@ForAll long seed) {
        TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            List<Effect> effects = new ArrayList<>();
            for (int i = 1 + random.nextInt(5); i > 0; i--) {
                effects.add(effect(random));
            }
            List<String> read = new ArrayList<>();
            PowerLossDisk disk = new PowerLossDisk();
            try {
                try (LogWriter writer = WriteAheadLog.open(disk, LogKit.ONE_FILE, (seq, time, count, in) -> { }).writer()) {
                    writer.append(EffectCodec.toLog(new CommitRecord(1, 5, effects, 1)));
                    writer.flush();
                    writer.sync();
                }
                WriteAheadLog.open(disk.afterPowerLoss(), LogKit.ONE_FILE, (seq, time, count, in) ->
                        EffectCodec.read(seq, count, in).forEach(e -> read.add(text(e)))).writer().close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            assertEquals(effects.stream().map(ReplayProperties::text).toList(), read);
            return null;
        });
    }

    private static byte[] bytes(Random random) {
        byte[] bytes = new byte[random.nextInt(4) == 0 ? 0 : random.nextInt(40)];
        random.nextBytes(bytes);
        return bytes;
    }

    private static Key[] keys(Random random) {
        Key[] keys = new Key[random.nextInt(4)];
        Arrays.setAll(keys, i -> Key.of(bytes(random)));
        return keys;
    }

    private static byte[][] values(Random random, int count) {
        byte[][] values = new byte[count][];
        Arrays.setAll(values, i -> bytes(random));
        return values;
    }

    private static Effect effect(Random random) {
        Key key = Key.of(bytes(random));
        long at = random.nextBoolean() ? Expiry.NONE : random.nextLong();
        long generation = 1 + random.nextLong(Long.MAX_VALUE - 1);
        return switch (random.nextInt(5)) {
            case 0 -> new Effect.Put(key, bytes(random), at);
            case 1 -> new Effect.Delete(key);
            case 2 -> new Effect.Expire(key, at);
            case 3 -> {
                long head = random.nextLong() >> 1;
                yield new Effect.ListWrite(key, new ListHeader(generation, head, head + 1 + random.nextInt(1000), at),
                        random.nextLong(), values(random, random.nextInt(4)));
            }
            default -> {
                Key[] fields = keys(random);
                yield new Effect.HashWrite(key, new HashHeader(generation, 1 + random.nextInt(1000), at), fields,
                        values(random, fields.length), keys(random));
            }
        };
    }

    private static String text(Effect effect) {
        return switch (effect) {
            case Effect.Put p -> "put " + hex(p.key()) + " " + p.at() + " " + hex(Key.of(p.value()));
            case Effect.Delete d -> "delete " + hex(d.key());
            case Effect.Expire x -> "expire " + hex(x.key()) + " " + x.at();
            case Effect.ListWrite w -> "list " + hex(w.key()) + " " + w.header() + " " + w.first() + " "
                    + Arrays.stream(w.elements()).map(e -> hex(Key.of(e))).toList();
            case Effect.HashWrite w -> "hash " + hex(w.key()) + " " + w.header() + " "
                    + Arrays.stream(w.fields()).map(ReplayProperties::hex).toList() + " "
                    + Arrays.stream(w.values()).map(v -> hex(Key.of(v))).toList() + " "
                    + Arrays.stream(w.removed()).map(ReplayProperties::hex).toList();
        };
    }

    private static String hex(Key key) {
        return java.util.HexFormat.of().formatHex(key.toByteArray());
    }

    /** Random writes, then a log cut at a random byte: the state is that after the first P writes, for the P it reports. */
    @Property
    void aLogCutAnywhereGivesTheStateAfterItsWholeRecords(@ForAll long seed) {
        String recovered = TryTimeLimit.run(() -> {
            Random random = new Random(seed);
            Command[] commands = new Command[1 + random.nextInt(25)];
            Arrays.setAll(commands, i -> command(random, i));
            List<CommitRecord> records = LogKit.records(commands);
            try {
                PowerLossDisk whole = LogKit.disk(records);
                String name = LogKit.firstFile(whole);
                byte[] bytes = whole.bytes(name);
                PowerLossDisk disk = new PowerLossDisk();
                int length = random.nextInt(5) == 0 ? bytes.length : random.nextInt(bytes.length + 1);
                disk.put(name, Arrays.copyOf(bytes, length));
                DurableLog log = LogKit.recover(disk);
                int through = Math.toIntExact(log.state().lastSeq());
                assertEquals(LogKit.content(LogKit.apply(records.subList(0, through))), LogKit.content(log.state().store()));
                assertTrue(length < bytes.length || through == records.size(), "a whole log is recovered whole");
                return through == 0 ? "nothing" : through == records.size() ? "all" : "a part";
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        Statistics.label("recovered").collect(recovered);
        Statistics.label("recovered").coverage(c -> c.check("a part").percentage(p -> p >= 5));
    }

    /** Of any type, on few keys, so that most of them meet earlier ones. */
    static Command command(Random random, int i) {
        String key = KEYS[random.nextInt(KEYS.length)];
        String value = Integer.toString(i);
        return switch (random.nextInt(14)) {
            case 0, 1 -> Cmd.set(key, value);
            case 2 -> Cmd.setPx(key, value, 1 + random.nextInt(10));
            case 3 -> Cmd.del(key, KEYS[random.nextInt(KEYS.length)]);
            case 4 -> Cmd.pexpire(key, random.nextInt(10));
            case 5 -> Cmd.persist(key);
            case 6 -> Cmd.incr(key);
            case 7 -> Cmd.mset(key, value, KEYS[random.nextInt(KEYS.length)], value + "m");
            case 8 -> Cmd.rpush(key, value, value + "r");
            case 9 -> Cmd.lpush(key, value);
            case 10 -> random.nextBoolean() ? Cmd.lpop(key) : Cmd.rpop(key);
            case 11, 12 -> Cmd.hset(key, "f" + random.nextInt(3), value);
            default -> Cmd.hdel(key, "f" + random.nextInt(3));
        };
    }
}
