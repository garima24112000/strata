package io.github.garima24112000.strata.engine;

import io.github.garima24112000.strata.storage.SecretForms;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** Looks for the log id and the secret of a real log directory in what a server shows. For the server's tests. */
public final class LogSecrets {
    private LogSecrets() {
    }

    /** The forms found in {@code shown}; empty if nothing is. */
    public static List<String> shownIn(byte[] shown, Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            Path first = files.filter(f -> f.getFileName().toString().endsWith(".log")).sorted().findFirst().orElseThrow();
            return SecretForms.in(shown, Files.readAllBytes(first));
        }
    }
}
