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
