package io.github.garima24112000.strata.faults;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The table of ADR-005, section 1, written down a second time, in another way and without a thought for speed: every question is
 * answered by going through all calls again from the first one. It knows no failed syncs of files and no torn sectors.
 *
 * <p>Its idea: a sector is as the system showed it at some moment since the last sync of the file began, and a set of changed names
 * is any choice among those since the last sync of the directory began, and those that a failed sync of the directory should have saved.
 */
final class SlowModel {
    private static final int SECTOR = 512;

    /** One call; the fields that a kind does not use are 0 or null. */
    private record Call(char kind, int file, int from, byte[] bytes, String name, String to, int began) {
    }

    private final List<Call> calls = new ArrayList<>();

    void create(int file, String name) {
        calls.add(new Call('c', file, 0, null, name, null, 0));
    }

    void write(int file, int from, byte[] bytes) {
        calls.add(new Call('w', file, from, bytes, null, null, 0));
    }

    void rename(int file, String from, String to) {
        calls.add(new Call('r', file, 0, null, from, to, 0));
    }

    void delete(int file, String name) {
        calls.add(new Call('d', file, 0, null, name, null, 0));
    }

    /** @param file -1 for the directory */
    int syncBegan(int file) {
        calls.add(new Call('b', file, 0, null, null, null, 0));
        return calls.size() - 1;
    }

    void syncEnded(int file, int began) {
        calls.add(new Call('e', file, 0, null, null, null, began));
    }

    void directorySyncFailed(int began) {
        calls.add(new Call('x', -1, 0, null, null, null, began));
    }

    /** What the system showed of a file after the first {@code n} calls. */
    private byte[] shown(int file, int n) {
        byte[] bytes = new byte[0];
        for (Call call : calls.subList(0, n)) {
            if (call.kind == 'w' && call.file == file) {
                bytes = Arrays.copyOf(bytes, Math.max(bytes.length, call.from + call.bytes.length));
                System.arraycopy(call.bytes, 0, bytes, call.from, call.bytes.length);
            }
        }
        return bytes;
    }

    /** Where the last sync that had ended after {@code n} calls began; everything before it is safe. */
    private int safe(int file, int n) {
        return calls.subList(0, n).stream().filter(c -> c.kind == 'e' && c.file == file).mapToInt(Call::began).max().orElse(0);
    }

    private boolean isName(int i) {
        return "crd".indexOf(calls.get(i).kind) >= 0;
    }

    /** The changes of names that failed syncs of the first {@code n} calls should have saved. No later sync saves them. */
    private Set<Integer> lost(int n) {
        Set<Integer> lost = new TreeSet<>();
        for (int i = 0; i < n; i++) {
            if (calls.get(i).kind == 'x') {
                lost.addAll(nameCalls(safe(-1, i), calls.get(i).began));
            }
        }
        return lost;
    }

    /** All that the names can be if the power fails after {@code n} calls. */
    private Set<Map<String, Integer>> choices(int n) {
        Set<Integer> sure = nameCalls(0, safe(-1, n));
        sure.removeAll(lost(n));
        Set<Integer> open = nameCalls(0, n);
        open.removeAll(sure);
        Set<Map<String, Integer>> choices = new HashSet<>();
        for (Set<Integer> kept : subsets(List.copyOf(open))) {
            kept.addAll(sure);
            choices.add(names(kept, sure));
        }
        return choices;
    }

    /** @param sure what these have removed is gone, whichever file it was */
    private Map<String, Integer> names(Set<Integer> kept, Set<Integer> sure) {
        Map<String, Integer> names = new TreeMap<>();
        for (int i = 0; i < calls.size(); i++) {
            Call call = calls.get(i);
            if (kept.contains(i)) {
                if (call.kind != 'c' && sure.contains(i)) {
                    names.remove(call.name);
                } else if (call.kind != 'c') {
                    names.remove(call.name, call.file);
                }
                if (call.kind != 'd') {
                    names.put(call.kind == 'c' ? call.name : call.to, call.file);
                }
            }
        }
        return names;
    }

    private Set<Integer> nameCalls(int from, int to) {
        Set<Integer> found = new TreeSet<>();
        for (int i = from; i < to; i++) {
            if (isName(i)) {
                found.add(i);
            }
        }
        return found;
    }

    Set<Map<String, ByteBuffer>> all() {
        int now = calls.size();
        Set<Map<String, ByteBuffer>> states = new HashSet<>();
        for (Map<String, Integer> names : choices(now)) {
            for (boolean oldBlocks : new boolean[] {false, true}) {
                List<Map<String, ByteBuffer>> built = List.of(new TreeMap<>());
                for (Map.Entry<String, Integer> name : names.entrySet()) {
                    List<Map<String, ByteBuffer>> more = new ArrayList<>();
                    for (ByteBuffer content : contents(name.getValue(), oldBlocks)) {
                        for (Map<String, ByteBuffer> state : built) {
                            Map<String, ByteBuffer> next = new TreeMap<>(state);
                            next.put(name.getKey(), content);
                            more.add(next);
                        }
                    }
                    built = more;
                }
                states.addAll(built);
            }
        }
        return states;
    }

    private static List<Set<Integer>> subsets(List<Integer> of) {
        List<Set<Integer>> all = new ArrayList<>(List.of(new TreeSet<>()));
        for (int one : of) {
            for (Set<Integer> without : List.copyOf(all)) {
                Set<Integer> with = new TreeSet<>(without);
                with.add(one);
                all.add(with);
            }
        }
        return all;
    }

    private Set<ByteBuffer> contents(int file, boolean oldBlocks) {
        int now = calls.size();
        int safe = safe(file, now);
        int syncedSize = shown(file, safe).length;
        Set<Integer> sizes = new TreeSet<>();
        for (int n = safe; n <= now; n++) {
            sizes.add(shown(file, n).length);
        }
        for (int end = SECTOR; end < shown(file, now).length; end += SECTOR) {
            if (end > syncedSize) {
                sizes.add(end);
            }
        }
        Set<ByteBuffer> contents = new HashSet<>();
        for (int size : sizes) {
            List<byte[]> built = List.of(new byte[size]);
            for (int from = 0; from < size; from += SECTOR) {
                Set<ByteBuffer> blocks = new HashSet<>();
                for (int n = safe; n <= now; n++) {
                    blocks.add(ByteBuffer.wrap(Arrays.copyOfRange(Arrays.copyOf(shown(file, n), from + SECTOR), from, from + SECTOR)));
                }
                byte[] old = oldBlocks && from >= syncedSize ? oldBlock(file, from) : null;
                if (old != null) { // in place of the zeros that were there before the first write
                    blocks.remove(ByteBuffer.wrap(new byte[SECTOR]));
                    blocks.add(ByteBuffer.wrap(old));
                }
                List<byte[]> more = new ArrayList<>();
                for (ByteBuffer block : blocks) {
                    for (byte[] start : built) {
                        byte[] next = start.clone();
                        System.arraycopy(block.array(), 0, next, from, Math.min(SECTOR, size - from));
                        more.add(next);
                    }
                }
                built = more;
            }
            built.forEach(bytes -> contents.add(ByteBuffer.wrap(bytes)));
        }
        return contents;
    }

    /** The block at this place of the file that was removed for good last, before the first write here; or null. */
    private byte[] oldBlock(int file, int from) {
        int firstWrite = 0;
        while (firstWrite < calls.size() && !(calls.get(firstWrite).kind == 'w' && calls.get(firstWrite).file == file
                && calls.get(firstWrite).from + calls.get(firstWrite).bytes.length > from
                && calls.get(firstWrite).from < from + SECTOR)) {
            firstWrite++;
        }
        if (firstWrite == calls.size()) {
            return null; // nothing was ever written here: a hole
        }
        byte[] found = null;
        int foundAt = -1;
        for (int other = 0; other < calls.size(); other++) {
            int gone = goneAt(other);
            byte[] bytes = shown(other, calls.size());
            if (gone >= 0 && gone < firstWrite && bytes.length > from && gone >= foundAt) {
                found = Arrays.copyOfRange(bytes, from, from + SECTOR);
                foundAt = gone;
            }
        }
        return found;
    }

    /** The end of the first sync after which no choice of names can bring the file back; -1 if there is none. */
    private int goneAt(int file) {
        if (calls.stream().noneMatch(call -> call.kind == 'c' && call.file == file)) {
            return -1;
        }
        for (int end = 0; end < calls.size(); end++) {
            if (calls.get(end).kind == 'e' && calls.get(end).file == -1) {
                Set<Integer> before = nameCalls(0, end);
                boolean created = before.stream().anyMatch(i -> calls.get(i).kind == 'c' && calls.get(i).file == file);
                if (created && !names(before, Set.of()).containsValue(file)
                        && choices(end + 1).stream().noneMatch(names -> names.containsValue(file))) {
                    return end;
                }
            }
        }
        return -1;
    }
}
