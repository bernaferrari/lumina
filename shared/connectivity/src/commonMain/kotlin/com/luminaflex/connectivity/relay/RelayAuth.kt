package com.luminaflex.connectivity.relay

internal data class RelayGetAuth(val url: String, val authorization: String?)

/** Builds a protected GET without ever placing the bearer token in its URL. */
internal fun relayGetAuth(baseUrl: String, path: String, deviceId: String?, token: String?): RelayGetAuth {
    val base = baseUrl.trim().trimEnd('/')
    val url = "$base$path"
    val effectiveDeviceId = deviceId?.trim()?.takeIf { it.isNotEmpty() }
    val effectiveToken = token?.trim()?.takeIf { it.isNotEmpty() }
    if (effectiveDeviceId == null || effectiveToken == null) return RelayGetAuth(url, null)
    val separator = if (url.contains('?')) '&' else '?'
    return RelayGetAuth(
        url = "$url${separator}deviceId=${effectiveDeviceId.encodeUrlQuery()}",
        authorization = "Bearer $effectiveToken",
    )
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
