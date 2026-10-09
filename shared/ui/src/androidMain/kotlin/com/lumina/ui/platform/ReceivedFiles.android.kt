package com.lumina.ui.platform

actual fun canRevealReceivedFiles(): Boolean = false

actual suspend fun showReceivedFiles(): Result<Unit> =
    Result.failure(UnsupportedOperationException("Open received files isn’t available on this device yet."))
