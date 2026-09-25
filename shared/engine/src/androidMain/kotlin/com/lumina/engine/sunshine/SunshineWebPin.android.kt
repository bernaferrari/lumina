package com.lumina.engine.sunshine

// TODO: enter the PIN through Sunshine's web API on this platform too.
internal actual suspend fun sunshinePostPin(
    host: String,
    username: String,
    password: String,
    pin: String,
    deviceName: String,
): Result<Unit> = Result.failure(UnsupportedOperationException("Enter the PIN on Sunshine’s page for now."))
