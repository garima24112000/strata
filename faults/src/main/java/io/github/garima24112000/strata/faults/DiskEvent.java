package io.github.garima24112000.strata.faults;

/** One line of the journal of a {@link PowerLossDisk}. A file is its number, because its name can change. */
sealed interface DiskEvent {
    /** The number that stands for the directory in the events of a sync. */
    int DIRECTORY = -1;

    /** A test put a file on the disk, synced with its name. It replaces one of the same name. */
    record Put(int file, String name, byte[] bytes) implements DiskEvent {
        @Override
        public String toString() {
            return "put " + name;
        }
    }

    record Create(int file, String name) implements DiskEvent {
        @Override
        public String toString() {
            return "create " + name + " (file " + file + ")";
        }
    }

    record Write(int file, int from, byte[] bytes) implements DiskEvent {
        int end() {
            return from + bytes.length;
        }

        @Override
        public String toString() {
            return "write file " + file + " " + from + ".." + end();
        }
    }

    record Rename(int file, String from, String to) implements DiskEvent {
        @Override
        public String toString() {
            return "rename " + from + " to " + to;
        }
    }

    record Delete(int file, String name) implements DiskEvent {
        @Override
        public String toString() {
            return "delete " + name;
        }
    }

    record SyncBegan(int target) implements DiskEvent {
        @Override
        public String toString() {
            return "sync of " + (target == DIRECTORY ? "the directory" : "file " + target) + " began";
        }
    }

    /** @param began the place in the journal where this sync began */
    record SyncEnded(int target, int began, boolean failed) implements DiskEvent {
        @Override
        public String toString() {
            return "sync of " + (target == DIRECTORY ? "the directory" : "file " + target) + (failed ? " failed" : " ended");
        }
    }

    /** Something that happened outside the disk, such as a reply that is about to leave. */
    record Note(Object what) implements DiskEvent {
        @Override
        public String toString() {
            return "note " + what;
        }
    }
}
