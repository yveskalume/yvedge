plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ktor)
    alias(libs.plugins.protobuf)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("dev.yveskalume.yvedge.server.MainKt")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.logback.classic)
    implementation(libs.sqlite.jdbc)
    implementation(libs.xz)
    implementation(libs.protobuf.java)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.ktor.server.test.host)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// cTrader Open API messages (server/src/main/proto, MIT licensed by Spotware; see LICENSE-spotware.txt).
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}" }
}

// The compiled web UI (web/dist) is bundled into the server jar so the whole app
// runs as a single local service. Build it with `npm --prefix web run build` first,
// or use `./gradlew :server:buildWeb`.
val webDist = rootProject.layout.projectDirectory.dir("web/dist")

tasks.register<Exec>("buildWeb") {
    group = "build"
    description = "Builds the React frontend (web/) with npm."
    workingDir = rootProject.file("web")
    commandLine("npm", "run", "build")
}

tasks.named<ProcessResources>("processResources") {
    from(webDist) { into("static") }
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
