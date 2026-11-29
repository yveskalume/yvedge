package dev.yveskalume.yvedge.server

import kotlinx.serialization.json.Json

val AppJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    classDiscriminator = "kind"
}
