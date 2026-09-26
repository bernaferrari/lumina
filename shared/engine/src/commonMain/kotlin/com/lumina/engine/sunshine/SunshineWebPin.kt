package com.lumina.engine.sunshine

/**
 * Enters a pairing [pin] through Sunshine's own web API (`POST /api/pin`).
 *
 * Currently unsupported on every platform: Sunshine's page is served over a
 * self-signed certificate and Lumina has no verified enrollment for the
 * intended host, so the server cannot be authenticated before the account's
 * credentials would be sent — and credentials must never be sent to an
 * unauthenticated server (see docs/SECURITY.md). Pairing uses Sunshine's
 * manual PIN flow until a verified enrollment path exists.
 */
suspend fun sunshineSubmitPin(host: String, username: String, password: String, pin: String, deviceName: String): Result<Unit> {
    if (!isSafeSunshineHost(host)) return Result.failure(IllegalArgumentException("That isn’t a Sunshine address."))
    if (pin.length !in 4..8 || !pin.all(Char::isDigit)) return Result.failure(IllegalArgumentException("The PIN must be digits."))
    return sunshinePostPin(host, username, password, pin, deviceName.take(64))
}

internal expect suspend fun sunshinePostPin(host: String, username: String, password: String, pin: String, deviceName: String): Result<Unit>
