package io.github.garima24112000.strata.faults;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.garima24112000.strata.storage.StorageFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** The simulated disk against {@link SlowModel}. A new seed on every run. */
class PowerLossDiskProperties {
    private static final List<String> NAMES = List.of("f", "g");

    /** Random calls, given to the disk and to the model. */
    private static final class Calls {
        private final Random random;
        private final PowerLossDisk disk = new PowerLossDisk();
        private final SlowModel model = new SlowModel();
        private final Map<String, Integer> numbers = new HashMap<>();
        private int files;

        private Calls(long seed) {
            random = new Random(seed);
        }

        private void next(boolean maySync) {
            String name = NAMES.get(random.nextInt(2));
            Integer file = numbers.get(name);
            try {
                if (file == null) {
                    disk.create(name);
                    numbers.put(name, files);
                    model.create(files++, name);
                    return;
                }
                switch (random.nextInt(maySync ? 10 : 7)) {
                    case 0 -> {
                        disk.delete(name);
                        model.delete(numbers.remove(name), name);
                    }
                    case 1 -> {
                        String other = NAMES.get(1 - NAMES.indexOf(name));
                        disk.rename(name, other);
                        model.rename(numbers.remove(name), name, other);
                        numbers.put(other, file);
                    }
                    case 2, 3, 4, 5, 6 -> {
                        StorageFile open = disk.open(name);
                        byte[] bytes = new byte[1 + random.nextInt(random.nextBoolean() ? 900 : 100)];
                        Arrays.fill(bytes, (byte) (1 + random.nextInt(100)));
                        int at = random.nextInt(4) > 0 ? (int) open.size() : random.nextInt((int) open.size() + 1);
                        open.write(ByteBuffer.wrap(bytes), at);
                        model.write(file, at, bytes);
                    }
                    case 7 -> sync(file, () -> disk.open(name).force(true));
                    default -> {
                        if (random.nextInt(3) == 0) {
                            disk.failDirectorySyncs(1);
                        }
                        sync(-1, disk::sync);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private interface Sync {
            void run() throws IOException;
        }

        /** Sometimes another call comes while the sync runs. */
        private void sync(int target, Sync sync) throws IOException {
            int[] began = {0};
            disk.syncsTake(() -> {
                began[0] = model.syncBegan(target);
                if (random.nextInt(3) == 0) {
                    next(false);
                }
                return 0;
            });
            try {
                sync.run();
                model.syncEnded(target, began[0]);
            } catch (IOException e) { // injected, and only for the directory
                model.directorySyncFailed(began[0]);
            }
        }
    }

    private static Map<String, ByteBuffer> comparable(DiskState state) {
        Map<String, ByteBuffer> files = new TreeMap<>();
        state.files().forEach((name, bytes) -> files.put(name, ByteBuffer.wrap(bytes)));
        return files;
    }

    /** The first few, as text. */
    private static List<String> onlyIn(Set<Map<String, ByteBuffer>> these, Set<Map<String, ByteBuffer>> others) {
        return these.stream().filter(state -> !others.contains(state)).limit(3).map(state -> {
            StringBuilder text = new StringBuilder();
            state.forEach((name, bytes) -> text.append(name).append('=').append(Arrays.toString(bytes.array())).append(' '));
            return text.toString();
        }).toList();
    }

    /** Neither a state too few, which would hide bugs, nor one too many, which would report bugs that are none. */
    @Property(tries = 3000)
    void theDiskLeavesExactlyTheStatesOfTheModel(@ForAll @IntRange(min = 1, max = 14) int length, @ForAll long seed) {
        TryTimeLimit.run(() -> {
            Calls calls = new Calls(seed);
            for (int i = 0; i < length; i++) {
                calls.next(true);
                if (calls.disk.cutAt(calls.disk.calls()).loosePieces() > 7) {
                    return null; // too many states for the slow model
                }
            }
            PowerCut cut = calls.disk.cutAt(calls.disk.calls());
            Set<Map<String, ByteBuffer>> states = new HashSet<>();
            cut.all(state -> states.add(comparable(state)));
            Set<Map<String, ByteBuffer>> expected = calls.model.all();
            assertEquals(List.of(), onlyIn(expected, states), () -> "states too few at " + cut);
            assertEquals(List.of(), onlyIn(states, expected), () -> "states too many at " + cut);
            return null;
        });
    }
}
