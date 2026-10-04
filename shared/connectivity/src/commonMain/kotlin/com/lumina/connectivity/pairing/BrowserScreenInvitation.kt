package com.lumina.connectivity.pairing

import com.lumina.domain.model.BrowserScreenRoute
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** The credential is intentionally absent from observable preview and routing models. */
internal class BrowserScreenInvitation(val route: BrowserScreenRoute, val credential: String) {
    val hostId: String get() = browserScreenHostId(route, credential)
    override fun toString(): String = "BrowserScreenInvitation(credential=<redacted>)"
}

internal fun browserScreenHostId(route: BrowserScreenRoute, credential: String): String = "browser_" + CertificateFingerprint.sha256Hex(
    "${route.applicationOrigin}\n${route.relayOrigin}\n${route.deviceId}\n$credential".encodeToByteArray(),
)

/** Validate application and relay separately; a signaling response cannot select another origin. */
internal fun browserScreenOrigin(raw: String): String {
    require(raw.length in 1..2048 && raw.none { it.isWhitespace() || it.isISOControl() })
    val url = Url(raw)
    require(
        url.protocol == URLProtocol.HTTPS ||
            (url.protocol == URLProtocol.HTTP && url.host in setOf("localhost", "127.0.0.1", "::1")),
    )
    require(url.host.isNotBlank() && url.user.isNullOrEmpty() && url.password.isNullOrEmpty())
    require(url.parameters.isEmpty() && url.fragment.isEmpty())
    val host = if (':' in url.host) "[${url.host}]" else url.host.lowercase()
    val port = if (url.port == url.protocol.defaultPort) "" else ":${url.port}"
    return "${url.protocol.name}://$host$port"
}

@OptIn(ExperimentalEncodingApi::class)
internal fun validBrowserScreenCredential(value: String): Boolean = runCatching {
    value.matches(Regex("[A-Za-z0-9+/]{43}=")) &&
        Base64.Default.decode(value).let {
            it.size == 32 && Base64.Default.encode(it) == value
        }
}.getOrDefault(false)

internal object BrowserScreenInvitationParser {
    fun parse(raw: String): Result<BrowserScreenInvitation> = runCatching {
        val value = raw.trim()
        require(value.length in 1..8192 && value.none { it.isWhitespace() || it.isISOControl() })
        require(value.count { it == '#' } == 1)
        val application = value.substringBefore('#')
        val applicationOrigin = browserScreenOrigin(application)
        val fragment = value.substringAfter('#')
        require(!Regex("%(?![0-9A-Fa-f]{2})").containsMatchIn(fragment))
        val parameters = parseQueryString(fragment)
        require(parameters.names().all { it in setOf("code", "device", "key", "relay") })
        fun field(name: String): String = requireNotNull(parameters.getAll(name)?.singleOrNull())
        val code = field("code").also { require(it.matches(Regex("[0-9]{6}"))) }
        val device = field("device").also { require(it.matches(Regex("[0-9]{9}"))) }
        val key = field("key").also { require(validBrowserScreenCredential(it)) }
        val relay = parameters.getAll("relay")?.let { values ->
            val rawRelay = values.single()
            val origin = browserScreenOrigin(rawRelay)
            require(Url(rawRelay).encodedPath in setOf("", "/"))
            origin
        } ?: applicationOrigin
        BrowserScreenInvitation(BrowserScreenRoute(applicationOrigin, relay, device, code), key)
    }.fold(
        onSuccess = { Result.success(it) },
        onFailure = { Result.failure(IllegalArgumentException("Invalid screen invitation. Ask the owner for a new invitation.")) },
    )
}
