plugins {
    id("strata.java-conventions")
}

dependencies {
    // The test disks implement storage's interfaces (ADR-005, section 2).
    api(project(":storage"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}
