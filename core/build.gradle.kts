plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    // Serialization annotations only: domain models are serializable so the server can
    // persist configs/results without duplicating DTOs. No Ktor or SQLite here.
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    // TA4J is used as an independent reference implementation to cross-check our indicators.
    testImplementation(libs.ta4j.core)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
