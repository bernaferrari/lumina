package com.luminaflex.plugins

import kotlinx.serialization.json.Json

private val manifestJson = Json { ignoreUnknownKeys = true }

fun parsePluginManifest(bytes: ByteArray): PluginMetadata {
    val json = bytes.decodeToString().substringBefore('\u0000')
    return manifestJson.decodeFromString(PluginMetadata.serializer(), json)
}
