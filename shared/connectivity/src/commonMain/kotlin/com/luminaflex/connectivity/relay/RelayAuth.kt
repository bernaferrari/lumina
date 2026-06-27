package com.luminaflex.connectivity.relay

/**
 * Builds the URL for a relay endpoint that now requires device/session auth
 * (GET /v1/bootstrap and GET /v1/devices). When the caller's [deviceId] and
 * [token] are both available they are appended as query params so the relay can
 * authorize the request; when either is missing (anonymous / first run) the plain
 * URL is returned and the caller skips the protected endpoint gracefully rather
 * than forcing a 401.
 *
 * Self-contained (no ktor `URLBuilder`, whose String-based construction is
 * JVM-only) so it works unchanged across every KMP target and stays unit-testable.
 */
internal fun relayAuthedUrl(
    baseUrl: String,
    path: String,
    deviceId: String?,
    token: String?,
): String {
    val base = baseUrl.trim().trimEnd('/')
    val url = "$base$path"
    val effectiveDeviceId = deviceId?.trim()?.takeIf { it.isNotEmpty() }
    val effectiveToken = token?.trim()?.takeIf { it.isNotEmpty() }
    if (effectiveDeviceId == null || effectiveToken == null) return url
    val separator = if (url.contains('?')) '&' else '?'
    return "$url${separator}deviceId=${effectiveDeviceId.encodeUrlQuery()}&token=${effectiveToken.encodeUrlQuery()}"
}

private const val HEX = "0123456789ABCDEF"

/** RFC 3986 percent-encoding of a query value (keeps the unreserved set intact). */
private fun String.encodeUrlQuery(): String {
    val bytes = encodeToByteArray()
    val builder = StringBuilder(bytes.size)
    for (byte in bytes) {
        val unsigned = byte.toInt() and 0xFF
        when (unsigned) {
            in 0x30..0x39, in 0x41..0x5A, in 0x61..0x7A, 0x2D, 0x2E, 0x5F, 0x7E ->
                builder.append(unsigned.toChar())
            else -> {
                builder.append('%')
                builder.append(HEX[unsigned ushr 4])
                builder.append(HEX[unsigned and 0x0F])
            }
        }
    }
    return builder.toString()
}
