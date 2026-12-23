package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The real directory: creation, the lock, the kinds of volume (ADR-004, sections 2 and 3). */
class LogDirectoryTest {
    @TempDir
    Path temp;

    private final List<String> warnings = new ArrayList<>();

    private RealDirectory open(Path path) throws IOException {
        return RealDirectory.open(path, warnings::add);
    }

    /** Runs in a process of its own: takes the lock, says so, and holds it until its input ends. */
    static final class OtherServer {
        private OtherServer() {
        }

        public static void main(String[] args) throws IOException {
            try (RealDirectory directory = RealDirectory.open(Path.of(args[0]), warning -> { })) {
                directory.lock();
                System.out.println("locked");
                while (System.in.read() >= 0) {
                    // Wait for the end of the input.
                }
            } catch (StartRefusedException e) {
                System.out.println("refused: " + e.getMessage());
            }
        }
    }

    private static Process otherServer(Path directory) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), OtherServer.class.getName(), directory.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static String firstLine(Process process) throws IOException {
        return new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)).readLine();
    }

    @Test
    void aSecondServerIsRefused() throws Exception {
        Process first = otherServer(temp);
        try (RealDirectory second = open(temp)) {
            assertEquals("locked", firstLine(first));
            StartRefusedException refused = assertThrows(StartRefusedException.class, second::lock);
            assertTrue(refused.getMessage().contains("in use by another server (process " + first.pid() + ")"),
                    refused.getMessage());

            // The system gives up the lock with the process, however it ends.
            first.destroyForcibly().waitFor();
            second.lock();
            assertEquals(ProcessHandle.current().pid() + "\n", Files.readString(temp.resolve("LOCK")));
        } finally {
            first.destroyForcibly();
        }
    }

    @Test
    void aRefusedAttemptInTheSameProcessDoesNotLoseTheLock() throws Exception {
        try (RealDirectory first = open(temp)) {
            first.lock();
            // Closing any channel on the file would give up the lock of the whole process.
            try (RealDirectory second = open(temp)) {
                assertThrows(StartRefusedException.class, second::lock);
            }
            Process other = otherServer(temp);
            try {
                String line = firstLine(other);
                assertTrue(line.startsWith("refused: "), line);
            } finally {
                other.destroyForcibly();
            }
        }
        try (RealDirectory third = open(temp)) {
            third.lock();
        }
    }

    @Test
    void aMissingDirectoryIsCreatedWithItsParents() throws IOException {
        Path path = temp.resolve("a/b/c");
        try (RealDirectory directory = open(path)) {
            assertTrue(Files.isDirectory(path));
            assertEquals(List.of(), directory.list());
            assertEquals(path.toRealPath(), directory.path());
        }
    }

    @Test
    void aFileInPlaceOfTheDirectoryIsAnError() throws IOException {
        Path file = Files.writeString(temp.resolve("file"), "x");
        assertThrows(FileAlreadyExistsException.class, () -> open(file));
        assertEquals("x", Files.readString(file));
    }

    @Test
    void filesAreCreatedOnceRenamedOverAndDeleted() throws IOException {
        try (RealDirectory directory = open(temp)) {
            for (String name : List.of("b", "a")) {
                try (StorageFile file = directory.create(name)) {
                    file.write(ByteBuffer.wrap(name.repeat(3).getBytes(StandardCharsets.US_ASCII)), 0);
                    file.force(true);
                    assertEquals(3, file.size());
                }
            }
            assertThrows(FileAlreadyExistsException.class, () -> directory.create("a"));
            assertEquals(List.of("a", "b"), directory.list());
            directory.rename("a", "b");
            directory.sync();
            assertEquals(List.of("b"), directory.list());
            assertEquals("aaa", Files.readString(temp.resolve("b")));
            directory.delete("b");
            assertEquals(List.of(), directory.list());
            assertTrue(directory.usableBytes() > 0);
        }
    }

    @Test
    void networkVolumesAreRefusedAndUnknownOnesGetAWarning() throws IOException {
        for (String type : List.of("apfs", "hfs", "ext4", "xfs")) {
            assertNull(RealDirectory.checkVolume(temp, type), type);
        }
        for (String type : List.of("nfs", "NFS4", "smbfs", "cifs", "webdav", "afpfs")) {
            StartRefusedException refused =
                    assertThrows(StartRefusedException.class, () -> RealDirectory.checkVolume(temp, type), type);
            assertTrue(refused.getMessage().contains("network volume (" + type + ")"), refused.getMessage());
        }
        assertTrue(RealDirectory.checkVolume(temp, "newfs").contains("has not been checked (newfs)"));
        open(temp).close();
        assertEquals(List.of(), warnings, "the disk the tests run on");
    }
}
