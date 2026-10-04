package com.lumina.engine.encode

/** Own the opened platform codec until startup transfers it to the encoder. */
internal fun <T> openStartedEncoder(open: () -> T, configureAndStart: (T) -> Unit, releaseOnFailure: (T) -> Unit): T {
    val created = open()
    try {
        configureAndStart(created)
        return created
    } catch (failure: Throwable) {
        try {
            releaseOnFailure(created)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}
