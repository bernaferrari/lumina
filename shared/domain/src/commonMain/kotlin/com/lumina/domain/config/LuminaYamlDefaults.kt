package com.lumina.domain.config

import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.LuminaConfig

/** Minimal YAML hints from `config/default.yaml` (no full parser). */
object LuminaYamlDefaults {
    /** Top-level keys understood by [mergeFromYamlText]; anything else is a packaging error worth a WARN. */
    private val knownTopLevelKeys =
        setOf("version", "app", "streaming", "connectivity", "security", "features", "plugins", "viewer")
    private val topLevelKeyPattern = Regex("""(?m)^([A-Za-z][A-Za-z0-9_-]*):""")

    /** The documented default from [com.lumina.domain.model.ConnectivitySettings]; swapping it for bundled values is not a user edit. */
    private val defaultStunUrls: List<String> = LuminaConfig().connectivity.stunUrls
    private val relayUrlPattern =
        Regex(
            """(?m)^\s*relayUrl:\s*(?:null|["']?(https?://[^\s"'#]+)["']?)\s*$""",
        )
    private val turnUrlPattern =
        Regex(
            """(?m)^\s*turnUrl:\s*(?:null|["']?([^\s"'#]+)["']?)\s*$""",
        )
    private val turnUserPattern = Regex("""(?m)^\s*turnUsername:\s*(\S+)\s*$""")
    private val turnCredPattern = Regex("""(?m)^\s*turnCredential:\s*(?:null|([^\s"'#]+))\s*$""")
    private val stunLinePattern = Regex("""^\s*-\s*["']?([^"'\n]+)["']?\s*$""")

    /** Apply bundled defaults without overwriting non-empty persisted fields. */
    fun mergeFromYamlText(base: LuminaConfig, yaml: String): LuminaConfig {
        warnUnknownTopLevelKeys(yaml)
        var out = mergeRelayFromYamlText(base, yaml)
        out = mergeConnectivityIceFromYaml(out, yaml)
        return out
    }

    fun mergeRelayFromYamlText(config: LuminaConfig, yaml: String): LuminaConfig {
        val match = relayUrlPattern.find(yaml) ?: return config
        val value = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return config
        if (!config.connectivity.relayUrl.isNullOrBlank()) return config
        return config.copy(connectivity = config.connectivity.copy(relayUrl = value.trimEnd('/')))
    }

    private fun mergeConnectivityIceFromYaml(config: LuminaConfig, yaml: String): LuminaConfig {
        val connectivityBlock = extractSection(yaml, "connectivity") ?: return config
        var conn = config.connectivity

        if (conn.stunUrls == defaultStunUrls || conn.stunUrls.isEmpty()) {
            parseStunUrls(connectivityBlock)?.let { conn = conn.copy(stunUrls = it) }
        }
        if (conn.turnUrl.isNullOrBlank()) {
            turnUrlPattern.find(connectivityBlock)?.groupValues?.getOrNull(1)?.let {
                conn = conn.copy(turnUrl = it.trim())
            }
        }
        if (conn.turnUsername.isNullOrBlank()) {
            turnUserPattern.find(connectivityBlock)?.groupValues?.getOrNull(1)?.let {
                conn = conn.copy(turnUsername = it.trim())
            }
        }
        if (conn.turnCredential.isNullOrBlank()) {
            turnCredPattern.find(connectivityBlock)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                conn = conn.copy(turnCredential = it.trim())
            }
        }
        return config.copy(connectivity = conn)
    }

    fun exportMinimalYaml(config: LuminaConfig): String = buildString {
        appendLine("version: 1")
        appendLine()
        appendLine("connectivity:")
        appendLine("  relayUrl: ${yamlScalar(config.connectivity.relayUrl)}")
        if (config.connectivity.stunUrls.isNotEmpty()) {
            appendLine("  stunUrls:")
            config.connectivity.stunUrls.forEach { appendLine("""    - "$it"""") }
        }
        config.connectivity.turnUrl?.let { appendLine("""  turnUrl: "$it"""") }
        config.connectivity.turnUsername?.let { appendLine("  turnUsername: $it") }
        // Sealed secret: never leaves the device in a plaintext export.
        appendLine("  turnCredential: null")
        appendLine()
        appendLine("app:")
        appendLine("  autoReconnectSessions: ${config.app.autoReconnectSessions}")
        appendLine("  transportPreference: ${config.app.transportPreference.name}")
    }

    private fun yamlScalar(value: String?): String = when {
        value.isNullOrBlank() -> "null"
        else -> "\"${value.trimEnd('/')}\""
    }

    private fun extractSection(yaml: String, section: String): String? {
        val start = Regex("""(?m)^$section:\s*$""").find(yaml)?.range?.last ?: return null
        val tail = yaml.substring(start + 1)
        val end = Regex("""(?m)^\S""").find(tail)?.range?.first ?: tail.length
        return tail.substring(0, end)
    }

    private fun parseStunUrls(section: String): List<String>? {
        val blockStart = section.indexOf("stunUrls:")
        if (blockStart < 0) return null
        val after = section.substring(blockStart)
        val lines = after.lineSequence().drop(1).takeWhile { it.startsWith(" ") || it.startsWith("\t") }
        val urls =
            lines
                .mapNotNull { line ->
                    stunLinePattern
                        .find(line.trim())
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }.toList()
        return urls.takeIf { it.isNotEmpty() }
    }

    private fun warnUnknownTopLevelKeys(yaml: String) {
        topLevelKeyPattern.findAll(yaml).forEach { match ->
            val key = match.groupValues.getOrNull(1) ?: return@forEach
            if (key !in knownTopLevelKeys) {
                LuminaLog.warn("LuminaYamlDefaults", "Unrecognized top-level key '$key' in YAML config; ignoring it.")
            }
        }
    }
}
