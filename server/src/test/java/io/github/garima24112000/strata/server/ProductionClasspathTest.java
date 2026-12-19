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
 * ADR-002, section 3 and ADR-003, section 8: no test-fixture class (the controllable commit stage)
 * is on the production server's runtime classpath. Gradle passes that classpath in
 * {@code strata.production.classpath}.
 */
@Tag("layer-independent") // starts no server, or tests virtual threads only: runs once, in :server:test
class ProductionClasspathTest {
    private static final String FIXTURE = "io/github/garima24112000/strata/engine/ControllableCommitStage.class";

    @Test
    void controllableCommitStageIsNotOnTheProductionClasspath() throws Exception {
        String classpath = System.getProperty("strata.production.classpath");
        assertTrue(classpath != null && !classpath.isBlank(), "the build passes the production classpath");
        List<String> entries = List.of(classpath.split(File.pathSeparator));
        boolean engineSeen = false;
        for (String entry : entries) {
            Path p = Path.of(entry);
            assertFalse(entry.contains("test-fixtures") || entry.contains("testFixtures"), "test fixtures on the classpath: " + entry);
            if (Files.isDirectory(p)) {
                assertFalse(Files.exists(p.resolve(FIXTURE)), "fixture class in " + entry);
            } else if (Files.isRegularFile(p) && entry.endsWith(".jar")) {
                try (JarFile jar = new JarFile(p.toFile())) {
                    assertFalse(jar.getEntry(FIXTURE) != null, "fixture class in " + entry);
                    engineSeen |= jar.getEntry("io/github/garima24112000/strata/engine/CommandExecutor.class") != null;
                }
            }
        }
        assertTrue(engineSeen, "the engine is on the production classpath (the check looked at the right thing): " + entries);
    }
}
