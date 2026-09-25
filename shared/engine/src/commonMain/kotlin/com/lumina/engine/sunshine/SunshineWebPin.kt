package com.lumina.engine.sunshine

/**
 * Enters a pairing [pin] through Sunshine's own web API (`POST /api/pin` on port 47990),
 * signed in with the Sunshine account the person typed. It does what they would do on
 * Sunshine's page, so they don't have to walk to the other computer.
 *
 * Sunshine's page uses a self-signed certificate, so this one request to [host] accepts it.
 * The credentials are used once and never stored.
 */
suspend fun sunshineSubmitPin(host: String, username: String, password: String, pin: String, deviceName: String): Result<Unit> {
    if (!isSafeSunshineHost(host)) return Result.failure(IllegalArgumentException("That isn’t a Sunshine address."))
    if (pin.length !in 4..8 || !pin.all(Char::isDigit)) return Result.failure(IllegalArgumentException("The PIN must be digits."))
    return sunshinePostPin(host, username, password, pin, deviceName.take(64))
}

internal expect suspend fun sunshinePostPin(host: String, username: String, password: String, pin: String, deviceName: String): Result<Unit>

/** Sunshine answers `{"status": true}` (or "true") when it accepted the PIN. */
internal fun sunshinePinAccepted(body: String): Boolean =
    Regex("\"status\"\\s*:\\s*\"?true\"?", RegexOption.IGNORE_CASE).containsMatchIn(body)

internal fun sunshinePinBody(pin: String, deviceName: String): String {
    fun escape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"").filter { it >= ' ' }
    return "{\"pin\":\"${escape(pin)}\",\"name\":\"${escape(deviceName)}\"}"
}
