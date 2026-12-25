plugins {
    id("strata.java-conventions")
    // SecretForms, which reads a log file's header: shared with the engine's fixtures, never on a production
    // runtime classpath. The test disks are in the module faults.
    `java-test-fixtures`
}

dependencies {
    testImplementation(project(":faults"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}
