package com.lumina.engine.sunshine

/** A host address accepted by the read-only Sunshine discovery probe. */
data class SunshineEndpoint(val host: String, val port: Int = DEFAULT_SUNSHINE_PORT) {
    init {
        require(isSafeSunshineHost(host)) { "Sunshine host must be a plain hostname or IP address" }
        require(port in 1..65535) { "Sunshine port is out of range" }
    }

    fun httpUrl(): String {
        val normalized = host.trim()
        val urlHost = if (normalized.contains(':') && !normalized.startsWith('[')) "[$normalized]" else normalized
        return "http://$urlHost:$port/serverinfo"
    }
}

data class SunshineServerInfo(
    val name: String,
    val uniqueId: String,
    /** Sunshine's GameStream codec bitmask; interpretation belongs to client policy. */
    val serverCodecModeSupport: UInt,
    /** A hint only; pairing is not established by `/serverinfo`. */
    val pairedHint: Boolean,
)

sealed interface SunshineProbeError {
    data class InvalidEndpoint(val message: String) : SunshineProbeError
    data class HttpFailure(val message: String) : SunshineProbeError
    data class InvalidResponse(val message: String) : SunshineProbeError
}

/** Sunshine's standard base port; HTTPS, RTSP, video, control and audio derive from it at fixed offsets. */
const val DEFAULT_SUNSHINE_PORT = 47989

internal fun isSafeSunshineHost(value: String): Boolean {
    val host = value.trim()
    if (host.isEmpty() || host.length > 253 || host.any { it == '/' || it == '\\' || it.isWhitespace() }) return false
    if (host == "localhost") return true
    if (host.startsWith("[") || host.endsWith("]") || host.contains(':')) {
        if (host.startsWith('[') != host.endsWith(']')) return false
        return host.removePrefix("[").removeSuffix("]").matches(Regex("[0-9a-fA-F:.]{2,45}"))
    }
    return host.split('.').all { label ->
        label.isNotEmpty() &&
            label.length <= 63 &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }
    }
}

internal fun parseSunshineServerInfo(xml: String): Result<SunshineServerInfo> {
    if (xml.length > MAX_SERVERINFO_BYTES) return Result.failure(IllegalArgumentException("serverinfo response is too large"))
    if (xml.contains("<!DOCTYPE", ignoreCase = true) || xml.contains("<!ENTITY", ignoreCase = true)) {
        return Result.failure(IllegalArgumentException("DTD and entities are not allowed"))
    }
    val root = Regex("<root\\b([^>]*)>", RegexOption.IGNORE_CASE).find(xml)
        ?: return Result.failure(IllegalArgumentException("serverinfo XML has no root element"))
    val statusCode = Regex("status_code\\s*=\\s*['\"](\\d+)['\"]", RegexOption.IGNORE_CASE)
        .find(root.groupValues[1])?.groupValues?.get(1)?.toIntOrNull()
    if (statusCode != 200) return Result.failure(IllegalArgumentException("serverinfo status_code is not 200"))
    val fields = Regex("<([A-Za-z][A-Za-z0-9_.:-]*)\\b[^>]*>([^<>]{0,512})</\\1>")
        .findAll(xml)
        .associate { it.groupValues[1].lowercase() to decodeXmlText(it.groupValues[2].trim()) }
    val name = fields["hostname"] ?: return Result.failure(IllegalArgumentException("serverinfo hostname is missing"))
    val uniqueId = fields["uniqueid"] ?: return Result.failure(IllegalArgumentException("serverinfo uniqueid is missing"))
    val codecFlags = fields["servercodecmodesupport"]?.toUIntOrNull()
        ?: return Result.failure(IllegalArgumentException("serverinfo codec flags are missing"))
    val paired = fields["pairstatus"]?.let { it == "1" } ?: false
    return Result.success(
        SunshineServerInfo(
            name = name,
            uniqueId = uniqueId,
            serverCodecModeSupport = codecFlags,
            pairedHint = paired,
        ),
    )
}

internal const val MAX_SERVERINFO_BYTES = 64 * 1024

private fun decodeXmlText(value: String): String = value
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")
