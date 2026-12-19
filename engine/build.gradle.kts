plugins {
    id("strata.java-conventions")
    // ControllableCommitStage lives in test fixtures (ADR-003, section 8): shared with the server's
    // tests and its manual test server, never on a production runtime classpath.
    `java-test-fixtures`
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}

// The executor's cost per command (step 4.1). Not a test and not in ci.sh; numbers go to the
// results log.
tasks.register<JavaExec>("executorCostBench") {
    description = "Times the executor per command with a full inbox (no network)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.engine.ExecutorCostBench"
    maxHeapSize = "4g"
    jvmArgs("-Xms4g", "-XX:+UseG1GC")
}
