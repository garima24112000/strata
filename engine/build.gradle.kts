plugins {
    id("strata.java-conventions")
    // ControllableCommitStage lives in test fixtures (ADR-003, section 8): shared with the server's
    // tests and its manual test server, never on a production runtime classpath.
    `java-test-fixtures`
}

dependencies {
    implementation(project(":storage"))

    // The test disks (ADR-005, section 2). The fixtures pass them on to the server's tests, which may not use storage itself.
    testFixturesImplementation(project(":faults"))
    testFixturesImplementation(testFixtures(project(":storage")))
    testImplementation(project(":faults"))
    testImplementation(testFixtures(project(":storage")))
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

// Memory per key with and without an expiry (step 4.1): a class histogram of 1,000,000 keys each
// way. Not a test and not in ci.sh; numbers go to the results log.
tasks.register<JavaExec>("expiryMemoryBench") {
    description = "Prints a heap class histogram for 1,000,000 keys without and with an expiry."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.engine.ExpiryMemoryBench"
    maxHeapSize = "2g"
    jvmArgs("-Xms2g", "-XX:+UseG1GC")
}

tasks.register<JavaExec>("mgetMemoryBench") {
    description = "Prints the heap a held 1,048,575-element MGET reply costs and the executor's time per MGET."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.engine.MgetMemoryBench"
    maxHeapSize = "2g"
    jvmArgs("-Xms2g", "-XX:+UseG1GC")
}

tasks.register<JavaExec>("listMemoryBench") {
    description = "Prints the live heap per list element: one long list, many short lists, pending pushes."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.engine.ListMemoryBench"
    maxHeapSize = "2g"
    jvmArgs("-Xms2g", "-XX:+UseG1GC")
}

tasks.register<JavaExec>("hashMemoryBench") {
    description = "Prints the live heap per hash field: one large hash, many small hashes, pending HSETs."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.engine.HashMemoryBench"
    maxHeapSize = "2g"
    jvmArgs("-Xms2g", "-XX:+UseG1GC")
}
