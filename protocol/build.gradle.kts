plugins {
    id("strata.java-conventions")
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.platform.reporting)
}

// Manual testing: an interactive parser that reads one network piece per line from the terminal.
// It lives in test code, so it is never in the production jar. Run:
//   ./gradlew -q --console=plain :protocol:playground
tasks.register<JavaExec>("playground") {
    group = "verification"
    description = "Interactive RESP2 parser playground (test code only; see README)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.garima24112000.strata.protocol.ParserPlayground"
    standardInput = System.`in`
}
