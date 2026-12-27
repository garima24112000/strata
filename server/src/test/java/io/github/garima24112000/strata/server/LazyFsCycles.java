package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.server.CrashHarnessTest.Tally;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Cycles of {@link CrashHarnessTest} on LazyFS, for {@code scripts/lazyfs.sh} (ADR-005, section 7). LazyFS keeps what is not synced in
 * its own memory. After each kill of the server it forgets that, as a power failure does; or it writes a part of one write and dies.
 *
 * <p>Arguments: the level; {@code clear} or {@code torn}; the cycles; the cycles for each directory; where LazyFS is mounted; the directory
 * below it; its pipe for commands; its pipe for "finished"; and the command that mounts it (again).
 */
final class LazyFsCycles {
    private static final long WITHIN_SECONDS = 30;

    private LazyFsCycles() {
    }

    public static void main(String[] args) throws Exception {
        Persistence.Durability level = Persistence.Durability.valueOf(args[0].toUpperCase(Locale.ROOT));
        boolean torn = args[1].equals("torn");
        int cycles = Integer.parseInt(args[2]);
        int each = Integer.parseInt(args[3]);
        String name = args[0] + " " + args[1];
        mount(args[8]);
        // Open for reading and writing, so that opening never waits for LazyFS at the other end.
        try (RandomAccessFile commands = new RandomAccessFile(args[6], "rw"); RandomAccessFile finished = new RandomAccessFile(args[7], "rw")) {
            Tally all = Tally.NONE;
            long mostLost = 0;
            int lossy = 0;
            int lossyFlushes = 0;
            int shipped = 0;
            while (all.kills() < cycles) {
                long seed = new Random().nextLong();
                Lazy volume = new Lazy(torn, Path.of(args[4]), Path.of(args[5]), commands, finished, args[8], seed);
                Tally tally;
                try {
                    tally = CrashHarnessTest.cycles(level, Math.min(each, cycles - all.kills()), seed, volume);
                } catch (Exception | AssertionError e) {
                    System.out.println("lazyfs: FAIL " + name + ", seed " + seed + ": " + e.getMessage());
                    e.printStackTrace();
                    System.exit(1);
                    return;
                }
                all = all.plus(tally);
                mostLost = Math.max(mostLost, volume.mostLost);
                lossy += volume.lossy;
                lossyFlushes += volume.lossyFlushes;
                shipped += volume.shipped;
                System.out.println("lazyfs: " + name + ", seed " + seed + ": " + text(tally) + " (" + all.kills() + " of " + cycles + ")");
            }
            System.out.println("lazyfs: PASS " + name + ": " + text(all) + "; " + shipped + " kills with the shipped sizes; "
                    + (torn ? "a write torn before each kill" : lossy + " kills after which unsynced log bytes were gone, at most " + mostLost
                    + "; " + lossyFlushes + " after which unsynced bytes of a table or a manifest were gone"));
        }
        System.exit(0);
    }

    /** Not the tally's own text: under {@code everysec} acknowledged writes may be lost. */
    private static String text(Tally t) {
        return t.kills() + " kills explained, " + t.writes() + " writes there after them, " + t.found() + " of these without a reply, " + t.acknowledged()
                + " acknowledged writes kept, " + t.lost() + " lost, " + t.tables() + " tables, " + t.files() + " log files, " + t.deletedLogs()
                + " log files deleted, " + t.inFlush() + " kills in the middle of a flush, " + t.inDeletion() + " before the end of a deletion";
    }

    private static void mount(String command) throws IOException, InterruptedException {
        Process mount = new ProcessBuilder(command).inheritIO().start();
        if (!mount.waitFor(WITHIN_SECONDS, TimeUnit.SECONDS) || mount.exitValue() != 0) {
            throw new IOException("LazyFS could not be mounted; see its log");
        }
    }

    private static final class Lazy implements CrashHarnessTest.Volume {
        /** Of the three parts of the torn write, the ones that reach the disk. */
        private static final String[] KEPT = {"1", "2", "3", "1,2", "1,3", "2,3"};

        private static final String LOG = ".*\\.log";
        private static final String FLUSH = "table-.*|MANIFEST.*";

        private final boolean torn;
        private final Path mounted;
        private final Path below;
        private final RandomAccessFile commands;
        private final RandomAccessFile finished;
        private final String mountCommand;
        private final Random random;
        private final String directory;
        private long mostLost;
        private int lossy;
        private int lossyFlushes;
        private int shipped;

        private Lazy(boolean torn, Path mounted, Path below, RandomAccessFile commands, RandomAccessFile finished, String mountCommand, long seed) {
            this.torn = torn;
            this.mounted = mounted;
            this.below = below;
            this.commands = commands;
            this.finished = finished;
            this.mountCommand = mountCommand;
            this.random = new Random(seed + 1);
            this.directory = "data-" + Long.toHexString(seed);
        }

        @Override
        public Path data(Path harness) {
            return mounted.resolve(directory);
        }

        /**
         * As without LazyFS: mostly small, so that most servers write tables and delete log files, and some as shipped. For a torn write the
         * log is one large file, because LazyFS is told the name of the file before the write that it tears; then no log file is deleted.
         */
        @Override
        public CrashHarnessTest.Sizes sizes(Random any) {
            CrashHarnessTest.Sizes sizes = CrashHarnessTest.Volume.super.sizes(any);
            shipped += sizes.memtableBytes() == 0 ? 1 : 0;
            return torn ? new CrashHarnessTest.Sizes(64L << 20, sizes.memtableBytes()) : sizes;
        }

        @Override
        public boolean losesPower() {
            return true;
        }

        @Override
        public void beforeKill(Path data, long wait) throws Exception {
            if (torn) {
                Path file = below.resolve(directory).resolve(CrashHarnessTest.logFiles(data).getLast().getFileName());
                tell("lazyfs::torn-op::file=" + file + "::parts=3::persist=" + KEPT[random.nextInt(KEPT.length)]);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WITHIN_SECONDS);
                while (isThere(data)) { // the other clients go on writing
                    if (System.nanoTime() > end) {
                        throw new IOException("LazyFS tore no write");
                    }
                    Thread.sleep(1);
                }
            }
            CrashHarnessTest.Volume.super.beforeKill(data, wait);
        }

        /** LazyFS ends with the write that it tears, and then nothing at its mount point can be read. */
        private static boolean isThere(Path data) {
            try {
                CrashHarnessTest.logFiles(data);
                return true;
            } catch (IOException | UncheckedIOException e) {
                return false;
            }
        }

        @Override
        public long afterKill(Path data) throws Exception {
            if (torn) {
                mount(mountCommand); // what LazyFS had in its memory is gone with it
                return 0;
            }
            long before = bytes(data, LOG);
            long flushes = bytes(data, FLUSH);
            tell("lazyfs::clear-cache");
            FutureTask<String> answer = new FutureTask<>(finished::readLine);
            Thread.ofPlatform().daemon(true).start(answer);
            String line = answer.get(WITHIN_SECONDS, TimeUnit.SECONDS);
            if (!"finished::clear-cache".equals(line)) {
                throw new IOException("LazyFS answered: " + line);
            }
            long lost = before - bytes(data, LOG);
            mostLost = Math.max(mostLost, lost);
            lossy += lost > 0 ? 1 : 0;
            lossyFlushes += bytes(data, FLUSH) < flushes ? 1 : 0;
            return lost;
        }

        private void tell(String command) throws IOException {
            commands.write((command + "\n").getBytes(StandardCharsets.US_ASCII));
        }

        /** The size of the files whose names match. */
        private static long bytes(Path data, String names) throws IOException {
            long bytes = 0;
            try (Stream<Path> files = Files.list(data)) {
                for (Path file : files.filter(f -> f.getFileName().toString().matches(names)).toList()) {
                    bytes += Files.size(file);
                }
            }
            return bytes;
        }
    }
}
