plugins {
    id("strata.java-conventions")
    // The three test disks (ADR-004, section 11) live in test fixtures: shared with the engine's and the
    // server's tests, never on a production runtime classpath.
    `java-test-fixtures`
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}
