pluginManagement {
    includeBuild("build-logic")
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "strata"

include(
    "protocol",
    "server",
    "engine",
    "storage",
    "replication",
    "faults",
    "bench",
    "demo",
)
