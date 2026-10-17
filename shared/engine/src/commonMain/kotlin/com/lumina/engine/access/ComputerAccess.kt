package com.lumina.engine.access

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** What the person at the computer decided. Granted answers pair this device for good. */
data class AccessAnswer(
    val granted: Boolean,
    /** Why not, in words for people. */
    val message: String?,
    val hostName: String,
    val address: String,
    val fingerprintHex: String,
    val credential: String?,
    val deviceId: String?,
    val scopes: List<String>,
) {
    override fun toString(): String = "AccessAnswer(granted=$granted, host=$hostName, credential=<redacted>)"
}

/** A question on the computer's screen. Show [securityCode] meanwhile. */
interface PendingComputerAccess {
    /**
     * Six digits ("123 456") the computer shows too, made fresh for this request by both
     * sides together. Null when the computer turned the request down before asking anyone;
     * [answer] then returns that refusal at once.
     */
    val securityCode: String?

    /** Suspends until the person answers, about a minute at most. */
    suspend fun answer(): AccessAnswer

    /** Withdraws the question; the computer's prompt goes away. */
    fun cancel()
}

/** Puts "May <deviceName> connect?" on the computer at [address] (host:port). */
expect suspend fun askComputerAccess(address: String, deviceName: String): PendingComputerAccess

/** The same pairing a scanned code would make: `lumina://pair?n=&a=&f=&c=&d=&p=`. */
@OptIn(ExperimentalEncodingApi::class)
fun AccessAnswer.pairingLink(): String? {
    val credential = credential ?: return null
    val deviceId = deviceId ?: return null
    if (!granted || fingerprintHex.length != 64) return null
    val fingerprint = ByteArray(32) { fingerprintHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    val pin = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(fingerprint)
    return "lumina://pair?n=${encode(hostName)}&a=${encode(address)}&f=$pin&c=${encode(credential)}" +
        "&d=${encode(deviceId)}&p=${encode(scopes.joinToString(","))}"
}

private fun encode(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt() and 0xFF
        if (c.toChar().isLetterOrDigit() &&
            c < 128 ||
            c.toChar() in "-._~"
        ) {
            append(c.toChar())
        } else {
            append('%').append(c.toString(16).uppercase().padStart(2, '0'))
        }
    }
}
