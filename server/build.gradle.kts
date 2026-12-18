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
