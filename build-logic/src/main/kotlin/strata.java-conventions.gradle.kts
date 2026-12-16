// Shared settings for every Strata module.
import java.time.Duration
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    // Every warning is an error, in main and test code alike.
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Open Test Reporting XML records each test's engine in its unique ID ([engine:jqwik],
    // [engine:junit-jupiter]); scripts/ci.sh counts tests per engine from it. Takes effect in
    // modules that put junit-platform-reporting on their test runtime classpath.
    val outputDir = reports.junitXml.outputLocation
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf(
            "-Djunit.platform.reporting.open.xml.enabled=true",
            "-Djunit.platform.reporting.output.dir=${outputDir.get().asFile.absolutePath}",
        )
    }
    // Replays a failing jqwik property: ./gradlew :<module>:test --tests '<Class.method>' -PjqwikSeed=<seed>
    providers.gradleProperty("jqwikSeed").orNull?.let { systemProperty("strata.jqwik.seed", it) }
    // Each test has its own time limit (junit-platform.properties, PropertyLimitsHook). This is the
    // backstop for a hang outside them: the whole test task fails after 20 minutes.
    timeout = Duration.ofMinutes(20)
    testLogging {
        events(TestLogEvent.FAILED, TestLogEvent.SKIPPED)
        exceptionFormat = TestExceptionFormat.FULL
    }
}

val verifyModuleGraph = tasks.register<VerifyModuleGraph>("verifyModuleGraph") {
    group = "verification"
    description = "Checks this module's dependencies against the allowed-edge table."
    modulePath = project.path
    declaredEdges = provider {
        configurations.flatMap { configuration ->
            configuration.dependencies.withType<ProjectDependency>().map { "${configuration.name} -> ${it.path}" }
        }.distinct().sorted()
    }
    runtimeModules = configurations.named("runtimeClasspath")
        .flatMap { it.incoming.resolutionResult.rootComponent }
        .map { projectPathsReachableFrom(it) }
}

tasks.named("check") {
    dependsOn(verifyModuleGraph)
}
