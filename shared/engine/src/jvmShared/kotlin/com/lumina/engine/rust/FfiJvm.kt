package com.lumina.engine.rust

import uniffi.lumina_ffi.LuminaFfiException

internal fun ffiErrorMessage(error: LuminaFfiException): String = when (error) {
    is LuminaFfiException.NotInitialized -> "Engine not initialized"
    is LuminaFfiException.AlreadyConnected -> "Already connected"
    is LuminaFfiException.ConnectionFailed -> "Connection failed"
    is LuminaFfiException.NegotiationFailed -> error.v1
    is LuminaFfiException.Transport -> "Transport error"
    is LuminaFfiException.FileTransfer -> "File transfer failed"
    is LuminaFfiException.PeerUpdateRequired -> "Update Lumina on the other computer to transfer files."
    is LuminaFfiException.AuthFailed -> "Authentication failed"
    is LuminaFfiException.Crypto -> "Crypto error"
    is LuminaFfiException.InvalidInput -> "Invalid input"
    is LuminaFfiException.Timeout -> "Timed out"
}

internal inline fun <T> ffiJvmCall(block: () -> T): T = try {
    block()
} catch (error: LuminaFfiException) {
    throw FfiException(ffiErrorMessage(error), code = error::class.simpleName, cause = error)
}
