rootProject.name = "YvEdge"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// core: pure trading domain (no Ktor, no SQLite, no UI).
// server: Ktor HTTP API, SQLite persistence, data providers; serves the compiled web UI.
include(":core")
include(":server")
