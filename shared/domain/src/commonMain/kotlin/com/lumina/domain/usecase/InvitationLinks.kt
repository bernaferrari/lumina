package com.lumina.domain.usecase

import com.lumina.domain.model.SessionInvitation

/**
 * Pure, KMP-safe construction + parsing of session-invitation links. Kept free of
 * ktor's `URLBuilder` (String-based, JVM-only) so it runs unchanged on every target
 * and stays unit-testable without a network. [GenerateInvitationUseCase] delegates
 * building here; [com.lumina.ui.viewmodel.home.HomeConnectCoordinator] delegates
 * parsing here.
 */
object InvitationLinks {
    /** App deep-link scheme/authority: `lumina://connect?…`. */
    const val SCHEME = "lumina"
    const val AUTHORITY = "connect"

    private const val DEVICE_ID = "deviceId"
    private const val PASSWORD = "password"
    private const val RELAY = "relay"
    private const val CODE = "code"

    /**
     * App deep link: `lumina://connect?deviceId=…&relay=…&code=…`.
     * The long-lived device password is deliberately never embedded — links
     * are shared via chat/clipboard/browser history, so they carry only the
     * device id, relay, and a TTL'd single-use support code. Only present,
     * non-blank fields are emitted. Returns `null` when [invitation] has no
     * usable [SessionInvitation.deviceId].
     */
    fun buildDeepLink(invitation: SessionInvitation): String? {
        val deviceId = invitation.deviceId.trim()
        if (deviceId.isEmpty()) return null
        val params =
            buildList {
                add(DEVICE_ID to deviceId)
                invitation.relayUrl
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(RELAY to it) }
                invitation.supportCode
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(CODE to it) }
            }
        val query =
            params.joinToString(separator = "&") { (k, v) ->
                "$k=${percentEncode(v)}"
            }
        return "$SCHEME://$AUTHORITY?$query"
    }

    /**
     * Web fallback served by the relay host: `https://relay.example.com/#deviceId=…&code=…`.
     * Like [buildDeepLink], the device password is never embedded; the support
     * code (TTL'd, single-use) is the only credential carried. The relay URL is
     * not re-embedded. Returns `null` when there is no relay URL to host the page.
     */
    fun buildWebUrl(invitation: SessionInvitation): String? {
        val relayUrl = invitation.relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val deviceId = invitation.deviceId.trim()
        if (deviceId.isEmpty()) return null
        val params =
            buildList {
                add(DEVICE_ID to deviceId)
                invitation.supportCode
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { add(CODE to it) }
            }
        val fragment =
            params.joinToString(separator = "&") { (k, v) ->
                "$k=${percentEncode(v)}"
            }
        val base = relayUrl.trimEnd('/')
        return "$base/#$fragment"
    }

    /**
     * Inverse of [buildDeepLink] / [buildWebUrl]. Accepts:
     *  - `lumina://connect?deviceId=…&…`
     *  - `https://relay.example.com/#deviceId=…&…` (any `http(s)` URL whose fragment
     *    carries a `deviceId`)
     * Returns `null` for anything that is not a valid invitation link or lacks a device id.
     */
    fun parse(raw: String): SessionInvitation? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val lower = trimmed.lowercase()
        val appPrefix = "$SCHEME://$AUTHORITY"
        return when {
            lower.startsWith(appPrefix) -> {
                // The authority boundary is part of the security decision:
                // connect.evil.example must not parse as the connect authority.
                val afterPrefix = trimmed.substring(appPrefix.length)
                if (!afterPrefix.startsWith("?") && !afterPrefix.startsWith("/?")) return null
                // App links carry the relay host as a `relay=` query param.
                val query = afterPrefix.substringAfter('?').substringBefore('#')
                if (query.isEmpty()) return null
                parseQuery(query)
            }

            isHttpUrl(lower) && trimmed.contains('#') -> {
                val fragment = trimmed.substringAfter('#', missingDelimiterValue = "")
                if (fragment.isEmpty()) return null
                val relayUrl = trimmed.substringBefore('#').substringBefore('?').trimEnd('/')
                if (!isValidRelayUrl(relayUrl)) return null
                parseQuery(fragment)?.copy(relayUrl = relayUrl)
            }

            else -> null
        }
    }

    private fun isHttpUrl(lower: String): Boolean = lower.startsWith("https://") || lower.startsWith("http://")

    private fun parseQuery(query: String): SessionInvitation? {
        val pairs =
            query
                .split('&')
                .mapNotNull { pair ->
                    val eq = pair.indexOf('=')
                    if (eq < 0) null else percentDecode(pair.substring(0, eq)) to percentDecode(pair.substring(eq + 1))
                }.toMap()
        val deviceId = pairs[DEVICE_ID]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val relay = pairs[RELAY]?.trim()?.takeIf { it.isNotEmpty() }
        if (relay != null && !isValidRelayUrl(relay)) return null
        return SessionInvitation(
            deviceId = deviceId,
            // Legacy links may still carry a password; keep parsing it so old
            // shared links keep working, but new links never emit one.
            password = pairs[PASSWORD]?.trim()?.takeIf { it.isNotEmpty() },
            relayUrl = relay,
            supportCode = pairs[CODE]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun isValidRelayUrl(value: String): Boolean {
        val lower = value.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false
        if (value.any { it.isWhitespace() || it.isISOControl() }) return false
        val rest = value.substringAfter("://", missingDelimiterValue = "")
        val host = rest.takeWhile { it != '/' && it != ':' }
        return host.isNotEmpty()
    }

    private const val HEX = "0123456789ABCDEF"

    /** RFC 3986 percent-encoding: keeps the unreserved set `[A-Za-z0-9-._~]` intact. */
    private fun percentEncode(value: String): String {
        val bytes = value.encodeToByteArray()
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

    private fun percentDecode(value: String): String {
        if (value.isEmpty()) return value
        val bytes = ArrayList<Byte>(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '%' && i + 2 < value.length -> {
                    val hi = value[i + 1].hexDigit()
                    val lo = value[i + 2].hexDigit()
                    if (hi >= 0 && lo >= 0) {
                        bytes.add(((hi shl 4) or lo).toByte())
                        i += 3
                    } else {
                        bytes.add(c.code.toByte())
                        i += 1
                    }
                }
                c == '+' -> {
                    bytes.add(' '.code.toByte())
                    i += 1
                }
                else -> {
                    if (c.code < 0x80) {
                        bytes.add(c.code.toByte())
                        i += 1
                    } else if (c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()) {
                        value.substring(i, i + 2).encodeToByteArray().forEach(bytes::add)
                        i += 2
                    } else {
                        c.toString().encodeToByteArray().forEach(bytes::add)
                        i += 1
                    }
                }
            }
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun Char.hexDigit(): Int = when (this) {
        in '0'..'9' -> this - '0'
        in 'a'..'f' -> this - 'a' + 10
        in 'A'..'F' -> this - 'A' + 10
        else -> -1
    }
}
