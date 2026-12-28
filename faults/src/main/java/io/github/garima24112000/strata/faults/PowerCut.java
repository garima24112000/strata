package io.github.garima24112000.strata.faults;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A power failure at one place in the record of a {@link PowerLossDisk}: what is surely on the disk there, what is loose, and
 * the states that can be left (the table of ADR-005, section 1).
 *
 * <ul>
 *   <li>Sure is what was written before a sync <em>began</em>, once that sync has ended without an error.
 *   <li>Everything else is loose: each sector of a file on its own, as it was at the last sync or after any later write to it;
 *       the size of each file, whatever its data; each change of a name on its own.
 *   <li>What a failed sync should have written stays loose for good, also changes of names, until newer data or a newer change of the
 *       same name is synced over it.
 *   <li>Where data is missing there are zeros or, if the sector holds no synced byte, a block of a file that is gone.
 * </ul>
 */
public final class PowerCut {
    private static final int SECTOR = PowerLossDisk.SECTOR;
    /** {@link #all} refuses more: 2 to the power of this many states and their sizes. */
    private static final int MOST_PIECES_FOR_ALL = 14;
    private static final int RANDOM_STATES = 5;
    /** How many files that are gone are remembered, the last ones. */
    private static final int MOST_FREED = 6;

    /** A write, or what is left of one, that is not known to be on the disk. */
    private record Loose(int at, int from, byte[] bytes, boolean syncFailed) {
        int end() {
            return from + bytes.length;
        }
    }

    private static final class OnDisk {
        /** What is surely there. Its length is the size that is sure. */
        private byte[] sure = new byte[0];
        /** In the order of the calls. */
        private List<Loose> loose = new ArrayList<>();
        /** What the running system showed. */
        private byte[] shown = new byte[0];

        private int largestSize() {
            return Math.max(sure.length, shown.length);
        }
    }

    /** The loose writes to one sector of a file. */
    private record Sector(int file, int number, List<Loose> writes) {
        int from() {
            return number * SECTOR;
        }

        /** The places in the record of the writes to it, one for each version it can have. */
        int[] versions() {
            return writes.stream().mapToInt(Loose::at).distinct().toArray();
        }
    }

    private record NameChange(int at, DiskEvent change, boolean syncFailed) {
        /** The name that the change is about; of a rename, the new one. */
        String name() {
            return switch (change) {
                case DiskEvent.Create create -> create.name();
                case DiskEvent.Rename rename -> rename.to();
                case DiskEvent.Delete delete -> delete.name();
                default -> throw new IllegalArgumentException("not a change of a name: " + change);
            };
        }
    }

    /** @param since the place in the record from which on its blocks could be used again */
    private record Freed(byte[] bytes, int since) {
    }

    /** One thing that is kept or lost: a change of a name, or a sector. The other of the two is null. */
    private record Piece(int at, NameChange name, Sector sector) {
    }

    /** What a missing sector that was never synced shows. */
    private interface Missing {
        /** The old block, or null for zeros. */
        byte[] in(Sector sector);
    }

    private static final Missing ZEROS = sector -> null;

    /** Remembers whether there was an old block. */
    private static final class Noticing implements Missing {
        private final Missing missing;
        private boolean used;

        private Noticing(Missing missing) {
            this.missing = missing;
        }

        @Override
        public byte[] in(Sector sector) {
            byte[] old = missing.in(sector);
            used |= old != null;
            return old;
        }
    }

    /**
     * What a file holds, and whether it has a torn sector or a block of a file that is gone: the first {@code from} bytes of {@code sure}, then {@code rest}. Many of them are kept at a time, and they
     * differ only behind what is sure.
     */
    private record Content(byte[] sure, int from, byte[] rest, String what, boolean torn, boolean oldBlocks) {
        Content(byte[] bytes, String what) {
            this(bytes, what, false, false);
        }

        Content(byte[] bytes, String what, boolean torn, boolean oldBlocks) {
            this(bytes, 0, bytes, what, torn, oldBlocks);
        }

        byte[] bytes() {
            if (from == 0) {
                return rest;
            }
            byte[] bytes = Arrays.copyOf(sure, from + rest.length);
            System.arraycopy(rest, 0, bytes, from, rest.length);
            return bytes;
        }
    }

    private final Map<Integer, OnDisk> files = new HashMap<>();
    private final TreeMap<String, Integer> sureNames = new TreeMap<>();
    private final TreeMap<String, Integer> shownNames = new TreeMap<>();
    private final List<NameChange> looseNames = new ArrayList<>();
    private final List<Freed> freed = new ArrayList<>();
    private final List<Object> notes = new ArrayList<>();
    private int passed;
    private DiskEvent last;

    PowerCut(List<DiskEvent.Put> filesBefore, List<byte[]> freedBefore) {
        freedBefore.forEach(bytes -> freed.add(new Freed(bytes, -1)));
        filesBefore.forEach(this::put);
    }

    // ---- going through the record

    /** Moves the power failure behind {@code event}, the next one of the record. */
    void pass(DiskEvent event) {
        int at = passed++;
        last = event;
        switch (event) {
            case DiskEvent.Put put -> put(put);
            case DiskEvent.Write write -> {
                OnDisk file = files.get(write.file());
                if (file != null) { // otherwise it is deleted for good
                    file.shown = Arrays.copyOf(file.shown, Math.max(file.shown.length, write.end()));
                    System.arraycopy(write.bytes(), 0, file.shown, write.from(), write.bytes().length);
                    file.loose.add(new Loose(at, write.from(), write.bytes(), false));
                }
            }
            case DiskEvent.Create create -> {
                files.put(create.file(), new OnDisk());
                changeName(at, create);
            }
            case DiskEvent.Rename rename -> changeName(at, rename);
            case DiskEvent.Delete delete -> changeName(at, delete);
            case DiskEvent.SyncBegan began -> { }
            case DiskEvent.SyncEnded ended -> {
                if (ended.target() != DiskEvent.DIRECTORY) {
                    syncFile(files.get(ended.target()), ended.began(), ended.failed());
                } else if (ended.failed()) {
                    looseNames.replaceAll(loose -> loose.at() < ended.began() ? new NameChange(loose.at(), loose.change(), true) : loose);
                } else {
                    syncNames(ended.began(), at);
                }
            }
            case DiskEvent.Note note -> notes.add(note.what());
        }
    }

    private void put(DiskEvent.Put put) {
        OnDisk file = new OnDisk();
        file.sure = put.bytes();
        file.shown = put.bytes();
        files.put(put.file(), file);
        looseNames.removeIf(loose -> touches(loose.change(), put.name()));
        sureNames.put(put.name(), put.file());
        shownNames.put(put.name(), put.file());
    }

    private void changeName(int at, DiskEvent change) {
        apply(shownNames, change);
        looseNames.add(new NameChange(at, change, false));
    }

    private static boolean touches(DiskEvent change, String name) {
        return switch (change) {
            case DiskEvent.Create create -> create.name().equals(name);
            case DiskEvent.Rename rename -> rename.from().equals(name) || rename.to().equals(name);
            case DiskEvent.Delete delete -> delete.name().equals(name);
            default -> false;
        };
    }

    /** One change, whether or not those before it have been kept: a renamed file has its old name or the new one. */
    private static void apply(Map<String, Integer> names, DiskEvent change) {
        switch (change) {
            case DiskEvent.Create create -> names.put(create.name(), create.file());
            case DiskEvent.Rename rename -> {
                names.remove(rename.from(), rename.file());
                names.put(rename.to(), rename.file());
            }
            case DiskEvent.Delete delete -> names.remove(delete.name(), delete.file());
            default -> throw new IllegalArgumentException("not a change of a name: " + change);
        }
    }

    /** A change that is on the disk decides its names, whatever a failed sync has lost before it. */
    private static void applySynced(Map<String, Integer> names, DiskEvent change) {
        if (change instanceof DiskEvent.Rename rename) {
            names.remove(rename.from());
        } else if (change instanceof DiskEvent.Delete delete) {
            names.remove(delete.name());
        }
        apply(names, change);
    }

    private static void syncFile(OnDisk file, int began, boolean failed) {
        if (file == null) {
            return;
        }
        List<Loose> left = new ArrayList<>();
        for (Loose write : file.loose) {
            if (write.at() >= began || write.syncFailed()) {
                left.add(write);
            } else if (failed) {
                left.add(new Loose(write.at(), write.from(), write.bytes(), true));
            } else {
                file.sure = Arrays.copyOf(file.sure, Math.max(file.sure.length, write.end()));
                System.arraycopy(write.bytes(), 0, file.sure, write.from(), write.bytes().length);
                left = without(left, write.from(), write.end());
            }
        }
        file.loose = left;
    }

    /** Older writes, which a failed sync has lost, no longer matter where newer data is on the disk. */
    private static List<Loose> without(List<Loose> writes, int from, int to) {
        List<Loose> left = new ArrayList<>();
        for (Loose write : writes) {
            if (write.end() <= from || write.from() >= to) {
                left.add(write);
                continue;
            }
            if (write.from() < from) {
                left.add(part(write, write.from(), from));
            }
            if (write.end() > to) {
                left.add(part(write, to, write.end()));
            }
        }
        return left;
    }

    private static Loose part(Loose write, int from, int to) {
        return new Loose(write.at(), from, Arrays.copyOfRange(write.bytes(), from - write.from(), to - write.from()),
                write.syncFailed());
    }

    private void syncNames(int began, int now) {
        List<NameChange> synced = looseNames.stream().filter(loose -> loose.at() < began && !loose.syncFailed()).toList();
        synced.forEach(change -> applySynced(sureNames, change.change()));
        looseNames.removeAll(synced);
        List<NameChange> left = new ArrayList<>();
        for (NameChange loose : looseNames) {
            NameChange still = loose.syncFailed() ? without(loose, synced) : loose;
            if (still != null) {
                left.add(still);
            }
        }
        looseNames.clear();
        looseNames.addAll(left);
        // A file without any name, whose removal is on the disk: its blocks can be used again from now on.
        Set<Integer> used = new HashSet<>(sureNames.values());
        used.addAll(shownNames.values());
        looseNames.forEach(loose -> used.add(fileOf(loose.change())));
        for (int number : List.copyOf(new TreeSet<>(files.keySet()))) {
            if (!used.contains(number)) {
                freed.add(new Freed(files.remove(number).shown, now));
            }
        }
    }

    /** What a failed sync has lost no longer matters where a newer change of the name is on the disk. Null if nothing is left. */
    private static NameChange without(NameChange lost, List<NameChange> synced) {
        List<DiskEvent> newer = synced.stream().filter(change -> change.at() > lost.at()).map(NameChange::change).toList();
        if (newer.stream().noneMatch(change -> touches(change, lost.name()))) {
            return lost;
        }
        if (lost.change() instanceof DiskEvent.Rename rename && newer.stream().noneMatch(change -> touches(change, rename.from()))) {
            return new NameChange(lost.at(), new DiskEvent.Delete(rename.file(), rename.from()), true); // the old name can still be there
        }
        return null;
    }

    private static int fileOf(DiskEvent change) {
        return switch (change) {
            case DiskEvent.Create create -> create.file();
            case DiskEvent.Rename rename -> rename.file();
            case DiskEvent.Delete delete -> delete.file();
            default -> throw new IllegalArgumentException("not a change of a name: " + change);
        };
    }

    // ---- what there is to choose

    /** How many calls and notes came before the power failure. */
    public int calls() {
        return passed;
    }

    /** What the test noted before the power failure, in order. */
    public List<Object> notes() {
        return Collections.unmodifiableList(notes);
    }

    /** How many things are kept or lost, each on its own: sectors and changes of names. */
    public int loosePieces() {
        return pieces().size();
    }

    private List<Sector> sectors(int number) {
        TreeMap<Integer, List<Loose>> found = new TreeMap<>();
        for (Loose write : files.get(number).loose) {
            for (int sector = write.from() / SECTOR; sector <= (write.end() - 1) / SECTOR; sector++) {
                found.computeIfAbsent(sector, s -> new ArrayList<>()).add(write);
            }
        }
        List<Sector> sectors = new ArrayList<>();
        found.forEach((sector, writes) -> sectors.add(new Sector(number, sector, writes)));
        return sectors;
    }

    /** In the order in which they were last written. */
    private List<Piece> pieces() {
        List<Piece> pieces = new ArrayList<>();
        looseNames.forEach(name -> pieces.add(new Piece(name.at(), name, null)));
        for (int number : files.keySet()) {
            sectors(number).forEach(sector -> pieces.add(new Piece(sector.writes().getLast().at(), null, sector)));
        }
        pieces.sort(Comparator.comparingInt(Piece::at).thenComparingInt(p -> p.sector() == null ? 0 : p.sector().number()));
        return pieces;
    }

    private Map<String, Integer> namesWith(Predicate<NameChange> kept) {
        Map<String, Integer> names = new TreeMap<>(sureNames);
        looseNames.stream().filter(kept).forEach(loose -> apply(names, loose.change()));
        return names;
    }

    /** The old block at the same place of the file that was freed last. */
    private byte[] latestOldBlock(Sector sector) {
        for (Freed old : freed.reversed()) {
            if (couldTurnUpIn(sector, old) && old.bytes().length > sector.from()) {
                return Arrays.copyOfRange(old.bytes(), sector.from(), sector.from() + SECTOR);
            }
        }
        return null;
    }

    private boolean couldTurnUpIn(Sector sector, Freed old) {
        return sector.from() >= files.get(sector.file()).sure.length && old.since() < sector.writes().getFirst().at();
    }

    // ---- building a file

    /**
     * @param size the size the file has afterwards
     * @param versions for each of {@code sectors}: 0 if it was lost, n if it is as its nth version was
     */
    private byte[] build(OnDisk file, List<Sector> sectors, int size, int[] versions, Missing missing) {
        return build(file, sectors, 0, size, versions, missing);
    }

    /** The same without the first {@code start} bytes, which no sector may touch. */
    private byte[] build(OnDisk file, List<Sector> sectors, int start, int size, int[] versions, Missing missing) {
        byte[] bytes = Arrays.copyOfRange(file.sure, start, size);
        for (int i = 0; i < versions.length; i++) {
            Sector sector = sectors.get(i);
            int to = Math.min(size, sector.from() + SECTOR);
            if (sector.from() >= size) {
                continue;
            }
            if (versions[i] == 0) {
                byte[] old = missing.in(sector);
                if (old != null) {
                    System.arraycopy(old, 0, bytes, sector.from() - start, to - sector.from());
                }
                continue;
            }
            int through = sector.versions()[versions[i] - 1];
            for (Loose write : sector.writes()) {
                int from = Math.max(write.from(), sector.from());
                int end = Math.min(write.end(), to);
                if (write.at() <= through && from < end) {
                    System.arraycopy(write.bytes(), from - write.from(), bytes, from - start, end - from);
                }
            }
        }
        return bytes;
    }

    private DiskState state(Map<String, Integer> names, Map<Integer, Content> changed, String what, boolean harmsSynced) {
        Map<String, byte[]> found = new TreeMap<>();
        StringBuilder text = new StringBuilder(this + ": " + what);
        String[] torn = {null};
        boolean[] withOldBlocks = {false};
        names.forEach((name, number) -> {
            Content content = changed.get(number);
            found.put(name, content == null ? files.get(number).sure.clone() : content.bytes());
            if (content != null) {
                torn[0] = content.torn() ? name : torn[0];
                withOldBlocks[0] |= content.oldBlocks();
            }
            text.append("; ").append(name).append(content == null ? " as synced" : content.what());
        });
        List<byte[]> left = new ArrayList<>();
        freed.forEach(old -> left.add(old.bytes()));
        for (int number : new TreeSet<>(files.keySet())) { // what was cut off, or never got its name, may be on the disk all the same
            if (!names.containsValue(number) || !files.get(number).loose.isEmpty()) {
                left.add(files.get(number).shown);
            }
        }
        return new DiskState(text.toString(), found, List.copyOf(left.subList(Math.max(0, left.size() - MOST_FREED), left.size())),
                harmsSynced, torn[0], withOldBlocks[0]);
    }

    // ---- all states

    /**
     * Every state that can be left, without torn sectors. A sector that is missing shows zeros in one half of them, and in the
     * other half, if there is one, the old block at its place.
     */
    public void all(Consumer<DiskState> each) {
        if (loosePieces() > MOST_PIECES_FOR_ALL) {
            throw new IllegalStateException(loosePieces() + " loose pieces are too many for all states");
        }
        Set<Map<String, Integer>> outcomes = new LinkedHashSet<>();
        for (int kept = 0; kept < 1 << looseNames.size(); kept++) {
            int mask = kept;
            outcomes.add(namesWith(loose -> (mask >> looseNames.indexOf(loose) & 1) != 0));
        }
        Map<Integer, List<Content>> withZeros = new HashMap<>();
        Map<Integer, List<Content>> withOldBlocks = new HashMap<>();
        for (int number : files.keySet()) {
            withZeros.put(number, contents(number, ZEROS));
            withOldBlocks.put(number, contents(number, this::latestOldBlock));
        }
        for (Map<String, Integer> names : outcomes) {
            List<Integer> numbers = List.copyOf(new TreeSet<>(names.values()));
            combine(names, numbers, withZeros, new HashMap<>(), "", each);
            if (numbers.stream().anyMatch(n -> !sameBytes(withZeros.get(n), withOldBlocks.get(n)))) {
                combine(names, numbers, withOldBlocks, new HashMap<>(), "old blocks", each);
            }
        }
    }

    private static boolean sameBytes(List<Content> one, List<Content> other) {
        return one.size() == other.size() && bytesOf(one).equals(bytesOf(other));
    }

    private static List<ByteBuffer> bytesOf(Collection<Content> contents) {
        return contents.stream().map(content -> ByteBuffer.wrap(content.rest())).toList();
    }

    private void combine(Map<String, Integer> names, List<Integer> open, Map<Integer, List<Content>> contents,
            Map<Integer, Content> chosen, String what, Consumer<DiskState> each) {
        if (open.isEmpty()) {
            each.accept(state(names, chosen, what, false));
            return;
        }
        for (Content content : contents.get(open.getFirst())) {
            chosen.put(open.getFirst(), content);
            combine(names, open.subList(1, open.size()), contents, chosen, what, each);
        }
    }

    /** The sizes that are tried: those the file has had since it was synced, and at each end of a sector between them. */
    private TreeSet<Integer> sizes(OnDisk file) {
        TreeSet<Integer> sizes = new TreeSet<>(List.of(file.sure.length));
        for (Loose write : file.loose) {
            sizes.add(Math.max(write.end(), sizes.last()));
        }
        for (int end = (file.sure.length / SECTOR + 1) * SECTOR; end < sizes.last(); end += SECTOR) {
            sizes.add(end);
        }
        return sizes;
    }

    private List<Content> contents(int number, Missing missing) {
        OnDisk file = files.get(number);
        List<Sector> sectors = sectors(number);
        int start = Math.min(file.sure.length, sectors.stream().mapToInt(Sector::from).min().orElse(file.sure.length));
        Set<ByteBuffer> seen = new HashSet<>();
        List<Content> contents = new ArrayList<>();
        for (int size : sizes(file)) {
            int[] versions = new int[(int) sectors.stream().filter(sector -> sector.from() < size).count()];
            do {
                Noticing noticing = new Noticing(missing);
                byte[] rest = build(file, sectors, start, size, versions, noticing);
                if (seen.add(ByteBuffer.wrap(rest))) {
                    contents.add(new Content(file.sure, start, rest, describe(size, sectors, versions), false, noticing.used));
                }
            } while (next(versions, sectors));
        }
        return contents;
    }

    private static boolean next(int[] versions, List<Sector> sectors) {
        for (int i = 0; i < versions.length; i++) {
            if (versions[i] < sectors.get(i).versions().length) {
                versions[i]++;
                return true;
            }
            versions[i] = 0;
        }
        return false;
    }

    private static String describe(int size, List<Sector> sectors, int[] versions) {
        StringBuilder text = new StringBuilder(" of " + size + " bytes");
        for (int i = 0; i < versions.length; i++) {
            text.append(i == 0 ? ", sectors " : " ").append(sectors.get(i).number()).append(versions[i] == 0 ? "-" : "+" + versions[i]);
        }
        return text.toString();
    }

    // ---- some states

    /** Everything that is not sure is gone. */
    public DiskState nothingKept() {
        return choose("nothing kept", piece -> false, false);
    }

    /** Everything is there, synced or not: the disk was lucky. */
    public DiskState everythingKept() {
        return choose("everything kept", piece -> true, true);
    }

    /**
     * The states that are tried when there are too many for {@link #all}: nothing kept, everything kept, only the first piece lost,
     * only the last one kept, the last one lost, sizes without data, a tear at a byte, and some random ones. A few of the
     * random ones have a torn sector or old blocks.
     */
    public List<DiskState> usual(Random random) {
        List<Piece> pieces = pieces();
        if (pieces.isEmpty()) {
            return List.of(nothingKept());
        }
        Piece first = pieces.getFirst();
        Piece last = pieces.getLast();
        List<DiskState> states = new ArrayList<>(List.of(nothingKept(), everythingKept(),
                choose("only the first piece lost", piece -> piece != first, true, pieces),
                choose("only the last piece kept", piece -> piece == last, false, pieces),
                choose("only the last piece lost", piece -> piece != last, false, pieces),
                choose("sizes without data", piece -> piece.name() != null, true)));
        tornAtAByte(random).ifPresent(states::add);
        for (int i = 0; i < RANDOM_STATES; i++) {
            states.add(random(random));
        }
        return states;
    }

    private DiskState choose(String what, Predicate<Piece> kept, boolean sizesKept) {
        return choose(what, kept, sizesKept, pieces());
    }

    /** @param sizesKept each file has the largest size it had; otherwise it ends behind the last sector that was kept */
    private DiskState choose(String what, Predicate<Piece> kept, boolean sizesKept, List<Piece> pieces) {
        Set<Object> keptPieces = new HashSet<>();
        for (Piece piece : pieces) {
            if (kept.test(piece)) {
                keptPieces.add(piece.name() != null ? piece.name().at() : List.of(piece.sector().file(), piece.sector().number()));
            }
        }
        Map<Integer, Content> contents = new HashMap<>();
        for (int number : files.keySet()) {
            OnDisk file = files.get(number);
            List<Sector> sectors = sectors(number);
            int[] versions = new int[sectors.size()];
            int size = sizesKept ? file.largestSize() : file.sure.length;
            for (int i = 0; i < versions.length; i++) {
                Sector sector = sectors.get(i);
                if (keptPieces.contains(List.of(number, sector.number()))) {
                    versions[i] = sector.versions().length;
                    size = Math.max(size, Math.min(sector.from() + SECTOR, file.largestSize()));
                }
            }
            contents.put(number, new Content(build(file, sectors, size, versions, ZEROS), describe(size, sectors, versions)));
        }
        return state(namesWith(loose -> keptPieces.contains(loose.at())), contents, what, false);
    }

    /** Everything is kept, up to any byte of the unsynced end of one file. */
    private Optional<DiskState> tornAtAByte(Random random) {
        List<Integer> growing = files.keySet().stream().filter(n -> files.get(n).largestSize() > files.get(n).sure.length).toList();
        if (growing.isEmpty()) {
            return Optional.empty();
        }
        int number = growing.get(random.nextInt(growing.size()));
        OnDisk file = files.get(number);
        int size = file.sure.length + random.nextInt(file.largestSize() - file.sure.length);
        Map<Integer, Content> contents = allData();
        contents.put(number, new Content(Arrays.copyOf(contents.get(number).bytes(), size), " torn at byte " + size));
        return Optional.of(state(namesWith(loose -> true), contents, "a tear", false));
    }

    private Map<Integer, Content> allData() {
        Map<Integer, Content> contents = new HashMap<>();
        for (int number : files.keySet()) {
            List<Sector> sectors = sectors(number);
            int[] versions = sectors.stream().mapToInt(sector -> sector.versions().length).toArray();
            int size = files.get(number).largestSize();
            contents.put(number, new Content(build(files.get(number), sectors, size, versions, ZEROS), describe(size, sectors, versions)));
        }
        return contents;
    }

    /** Each piece kept or lost by chance; one in four shows old blocks, and one in ten has a torn sector. */
    private DiskState random(Random random) {
        return random(random, random.nextInt(10) == 0 ? any(looseSectors(), random) : null);
    }

    /** As one of the random states of {@link #usual}, and always with a torn sector. Empty if no sector is loose. */
    public Optional<DiskState> tornSector(Random random) {
        return Optional.ofNullable(any(looseSectors(), random)).map(torn -> random(random, torn));
    }

    private List<Sector> looseSectors() {
        return files.keySet().stream().flatMap(n -> sectors(n).stream()).toList();
    }

    private DiskState random(Random random, Sector torn) {
        double keep = List.of(0.1, 0.5, 0.9).get(random.nextInt(3));
        boolean oldBlocks = random.nextInt(4) == 0;
        Missing missing = oldBlocks ? sector -> anyOldBlock(sector, random) : ZEROS;
        Map<Integer, Content> contents = new HashMap<>();
        for (int number : files.keySet()) {
            OnDisk file = files.get(number);
            List<Sector> sectors = sectors(number);
            int[] versions = sectors.stream().mapToInt(s -> random.nextDouble() < keep ? 1 + random.nextInt(s.versions().length) : 0)
                    .toArray();
            boolean isTorn = torn != null && torn.file() == number;
            int size = isTorn || random.nextBoolean() ? file.largestSize()
                    : file.sure.length + random.nextInt(file.largestSize() - file.sure.length + 1);
            Noticing noticing = new Noticing(missing);
            byte[] bytes = build(file, sectors, size, versions, noticing);
            String what = describe(size, sectors, versions);
            if (isTorn) {
                tear(bytes, torn, random);
                what += ", sector " + torn.number() + " torn";
            }
            contents.put(number, new Content(bytes, what, isTorn, noticing.used));
        }
        return state(namesWith(loose -> random.nextDouble() < keep), contents, oldBlocks ? "random, old blocks" : "random", false);
    }

    private static Sector any(List<Sector> sectors, Random random) {
        return sectors.isEmpty() ? null : sectors.get(random.nextInt(sectors.size()));
    }

    private byte[] anyOldBlock(Sector sector, Random random) {
        List<Freed> possible = freed.stream().filter(old -> couldTurnUpIn(sector, old) && old.bytes().length > 0).toList();
        if (possible.isEmpty()) {
            return null;
        }
        byte[] old = possible.get(random.nextInt(possible.size())).bytes();
        int from = random.nextInt(4) > 0 ? sector.from() : random.nextInt((old.length - 1) / SECTOR + 1) * SECTOR;
        return from < old.length ? Arrays.copyOfRange(old, from, from + SECTOR) : null;
    }

    /** One part of the new data in this sector is there, the other is garbage. Synced bytes stay as they are. */
    private static void tear(byte[] bytes, Sector sector, Random random) {
        int from = Math.max(sector.from(), sector.writes().stream().mapToInt(Loose::from).min().orElseThrow());
        int to = Math.min(sector.from() + SECTOR, sector.writes().stream().mapToInt(Loose::end).max().orElseThrow());
        int middle = from + random.nextInt(to - from);
        boolean endIsGarbage = random.nextBoolean();
        for (Loose write : sector.writes()) {
            for (int at = Math.max(from, write.from()); at < Math.min(to, write.end()); at++) {
                bytes[at] = at >= middle == endIsGarbage ? (byte) random.nextInt() : write.bytes()[at - write.from()];
            }
        }
    }

    /**
     * A drive that destroys synced bytes in a sector to which it was writing. Empty if no loose write shares a sector with synced
     * bytes. Everything else is there. No guarantee covers this state ({@link DiskState#harmsSynced}).
     */
    public Optional<DiskState> harmedSector(Random random) {
        Sector sector = any(files.keySet().stream().flatMap(n -> sectors(n).stream())
                .filter(s -> s.from() < files.get(s.file()).sure.length).toList(), random);
        if (sector == null) {
            return Optional.empty();
        }
        Map<Integer, Content> contents = allData();
        byte[] bytes = contents.get(sector.file()).bytes();
        int syncedEnd = Math.min(sector.from() + SECTOR, files.get(sector.file()).sure.length);
        int end = Math.min(sector.from() + SECTOR, bytes.length);
        boolean endIsGarbage = random.nextBoolean();
        int from = endIsGarbage ? sector.from() + random.nextInt(syncedEnd - sector.from()) : sector.from();
        int to = endIsGarbage ? end : from + 1 + random.nextInt(end - from);
        for (int at = from; at < to; at++) {
            bytes[at] = (byte) random.nextInt();
        }
        contents.put(sector.file(), new Content(bytes, " with garbage from " + from + " to " + to + ", synced to " + syncedEnd));
        return Optional.of(state(namesWith(loose -> true), contents, "synced bytes harmed", true));
    }

    @Override
    public String toString() {
        return "power failure after call " + passed + (last == null ? "" : " (" + last + ")");
    }
}
