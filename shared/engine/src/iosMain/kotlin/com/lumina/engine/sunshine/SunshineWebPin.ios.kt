package com.lumina.engine.sunshine

// Deliberately unsupported, as on every platform (see sunshineSubmitPin in
// commonMain): Sunshine's page uses a self-signed certificate and Lumina has no
// verified enrollment for the host, so its Basic credentials must not be sent to
// POST /api/pin. Pairing uses Sunshine's manual PIN flow.
internal actual suspend fun sunshinePostPin(
    host: String,
    username: String,
    password: String,
    pin: String,
    deviceName: String,
): Result<Unit> = Result.failure(UnsupportedOperationException("Enter the PIN on Sunshine’s page for now."))
