package com.lumina.engine.sunshine

// Deliberately unsupported on this platform. Sunshine's web page is served
// over a self-signed certificate and Lumina has no verified enrollment for
// the intended host, so a client cannot authenticate it before sending the
// account's Basic credentials to POST /api/pin — credentials must never be
// sent to an unauthenticated server (see docs/SECURITY.md). Until a verified
// enrollment exists, pairing goes through Sunshine's manual PIN flow.
internal actual suspend fun sunshinePostPin(
    host: String,
    username: String,
    password: String,
    pin: String,
    deviceName: String,
): Result<Unit> = Result.failure(UnsupportedOperationException("Enter the PIN on Sunshine’s page for now."))
