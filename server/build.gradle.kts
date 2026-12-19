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

// The production server: ./gradlew :server:run --args='--port 6380'
application {
    mainClass = "io.github.garima24112000.strata.server.Main"
}

tasks.test {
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
//   scripts/compat.sh   (both connection layers; -PcompatServer=threads|event-loop runs one)
tasks.register<JavaExec>("compat") {
    group = "verification"
    description = "Compare replies with a real redis-server (needs -PredisServer=PATH; see scripts/compat.sh)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.server.CompatCompare"
    val production = configurations.runtimeClasspath
    val mainClasses = sourceSets["main"].output.classesDirs
    val redisServer = providers.gradleProperty("redisServer")
    val known = rootProject.file("scripts/compat/known-differences.tsv")
    val server = providers.gradleProperty("compatServer").orElse("threads")
    val out = layout.buildDirectory.dir(server.map { "compat/$it" })
    inputs.files(production)
    argumentProviders += CommandLineArgumentProvider {
        listOf(
            "--redis-server", redisServer.orNull ?: throw GradleException("compat needs -PredisServer=PATH"),
            "--strata-classpath", (production.get().files + mainClasses.files).joinToString(File.pathSeparator) { it.absolutePath },
            "--known", known.absolutePath,
            "--out", out.get().asFile.absolutePath,
            "--server", server.get(),
        )
    }
}

// The same server suite against the event loop (ADR-001): every class that starts a server through
// TestServer runs again with -Dstrata.test.server=event-loop. Classes tagged "layer-independent"
// start no server (or test virtual threads only) and run once, in :server:test.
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
