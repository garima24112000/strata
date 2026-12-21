package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR-002, section 3, ADR-003, section 8 and ADR-009, section 1: no test-fixture class (the
 * controllable commit stage, the manual clock) is on the production server's runtime classpath. Gradle passes that classpath in
 * {@code strata.production.classpath}.
 */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class ProductionClasspathTest {
    private static final List<String> FIXTURES = List.of("io/github/garima24112000/strata/engine/ControllableCommitStage.class",
            "io/github/garima24112000/strata/engine/ManualClock.class");

    @Test
    void noTestFixtureIsOnTheProductionClasspath() throws Exception {
        String classpath = System.getProperty("strata.production.classpath");
        assertTrue(classpath != null && !classpath.isBlank(), "the build passes the production classpath");
        List<String> entries = List.of(classpath.split(File.pathSeparator));
        boolean engineSeen = false;
        for (String entry : entries) {
            Path p = Path.of(entry);
            assertFalse(entry.contains("test-fixtures") || entry.contains("testFixtures"), "test fixtures on the classpath: " + entry);
            if (Files.isDirectory(p)) {
                for (String fixture : FIXTURES) {
                    assertFalse(Files.exists(p.resolve(fixture)), "fixture class " + fixture + " in " + entry);
                }
            } else if (Files.isRegularFile(p) && entry.endsWith(".jar")) {
                try (JarFile jar = new JarFile(p.toFile())) {
                    for (String fixture : FIXTURES) {
                        assertFalse(jar.getEntry(fixture) != null, "fixture class " + fixture + " in " + entry);
                    }
                    engineSeen |= jar.getEntry("io/github/garima24112000/strata/engine/CommandExecutor.class") != null;
                }
            }
        }
        assertTrue(engineSeen, "the engine is on the production classpath (the check looked at the right thing): " + entries);
    }
}
