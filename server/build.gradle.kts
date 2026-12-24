plugins {
    id("strata.java-conventions")
    application
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":engine"))

    // ControllableCommitStage (engine's test fixtures): server tests and the manual server only.
    testImplementation(testFixtures(project(":engine")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testImplementation(libs.jedis)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}

// The production server: ./gradlew :server:run --args='--port 6380', or the start script that
// installDist writes (build/install/server/bin/server). A server whose heap has run out must exit, not
// stay up without answering (ADR-002, section 4; OutOfMemoryExitTest): its own handler of a fatal error
// needs heap too, so the JVM ends the process at the first OutOfMemoryError, with exit code 3.
application {
    mainClass = "io.github.garima24112000.strata.server.Main"
    applicationDefaultJvmArgs = listOf("-XX:+ExitOnOutOfMemoryError")
}

tasks.test {
    // OutOfMemoryExitTest starts the server with its production start script.
    inputs.files(tasks.installDist).withPropertyName("installedServer")
    systemProperty("strata.production.install", layout.buildDirectory.dir("install/server").get().asFile.absolutePath)
    // CompatibilityMatrixTest reads the command table and looks for the tests and cases it names.
    systemProperty("strata.root", rootDir.absolutePath)
    inputs.files(
        rootProject.file("docs/compatibility.md"),
        rootProject.file("scripts/compat/known-differences.tsv"),
        rootProject.fileTree("compat/redis-py/suite") { include("*.py") },
        rootProject.fileTree("engine/src/test/java") { include("**/*.java") },
    ).withPropertyName("compatibilityMatrix").withPathSensitivity(PathSensitivity.RELATIVE)
    // The server suite against the virtual-thread layer, named here and not taken from ServerConfig's
    // default, so changing that default cannot change what this task covers (TestServer.taskLayer).
    systemProperty("strata.test.server", "threads")
    // ProductionClasspathTest checks that no test fixture is on the production runtime classpath.
    val production = configurations.runtimeClasspath
    inputs.files(production).withPropertyName("productionClasspath")
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Dstrata.production.classpath=" + production.get().files.joinToString(File.pathSeparator) {
            it.absolutePath
        } + File.pathSeparator + sourceSets["main"].output.classesDirs.asPath)
    }
}

// Manual testing: the server with a commit stage controlled from the terminal (ADR-003, section 8).
// It lives in test code, so it is never in the production jar. Run:
//   ./gradlew -q --console=plain :server:manualServer
tasks.register<JavaExec>("manualServer") {
    group = "verification"
    description = "Server with a console-controlled commit stage (test code only; see README)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.server.ManualServer"
    standardInput = System.`in`
}

// scripts/compat.sh: the same raw bytes to a real redis-server and to the production server, replies
// compared byte for byte. Needs redis-server, so it is not part of the build or ci.sh. Run:
//   scripts/compat.sh   (both connection layers; the task itself needs -PcompatServer=threads|event-loop)
tasks.register<JavaExec>("compat") {
    group = "verification"
    description = "Compare replies with a real redis-server (needs -PredisServer=PATH; see scripts/compat.sh)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.server.CompatCompare"
    val production = configurations.runtimeClasspath
    val mainOutput = sourceSets["main"].output // classes, and the version file INFO shows
    val redisServer = providers.gradleProperty("redisServer")
    val known = rootProject.file("scripts/compat/known-differences.tsv")
    val server = providers.gradleProperty("compatServer")
    val durability = providers.gradleProperty("compatDurability").orElse("always")
    val out = layout.buildDirectory.dir(server.map { "compat/$it" }.orElse("compat/unnamed"))
    inputs.files(production)
    argumentProviders += CommandLineArgumentProvider {
        listOf(
            "--redis-server", redisServer.orNull ?: throw GradleException("compat needs -PredisServer=PATH"),
            "--strata-classpath", (production.get().files + mainOutput.files).joinToString(File.pathSeparator) { it.absolutePath },
            "--known", known.absolutePath,
            "--out", out.get().asFile.absolutePath,
            "--server", server.orNull ?: throw GradleException("compat needs -PcompatServer=threads|event-loop"),
            "--durability", durability.get(),
        )
    }
}

// The same server suite against the event loop (ADR-001): every class that starts a server through
// TestServer runs again with -Dstrata.test.server=event-loop. Classes tagged "layer-independent"
// start no server, or test one layer's own mechanism and name that layer; they run once, in :server:test.
val testEventLoop = tasks.register<Test>("testEventLoop") {
    group = "verification"
    description = "Runs the server suite against the event-loop connection layer."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty("strata.test.server", "event-loop")
    useJUnitPlatform {
        excludeTags("layer-independent")
    }
    shouldRunAfter(tasks.test)
}
tasks.check {
    dependsOn(testEventLoop)
}

// scripts/crash.sh: many cycles of CrashHarnessTest. Not part of the build.
tasks.register<JavaExec>("crash") {
    group = "verification"
    description = "Kills and restarts the server many times (see scripts/crash.sh)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.server.CrashCycles"
    args(
        providers.gradleProperty("crashLevel").getOrElse("always"),
        providers.gradleProperty("crashCycles").getOrElse("10"),
        providers.gradleProperty("crashEach").getOrElse("50"),
    )
}

// scripts/bench-fairness.sh: writes the test runtime classpath, so the benchmark's server and
// clients run as separate JVMs without Gradle in between.
tasks.register("benchClasspath") {
    group = "verification"
    description = "Writes the classpath of LoopFairnessBench to build/bench-classpath.txt (scripts/bench-fairness.sh)."
    val classpath = sourceSets["test"].runtimeClasspath
    val out = layout.buildDirectory.file("bench-classpath.txt")
    dependsOn(tasks.named("testClasses"))
    inputs.files(classpath)
    outputs.file(out)
    doLast {
        out.get().asFile.writeText(classpath.asPath)
    }
}
