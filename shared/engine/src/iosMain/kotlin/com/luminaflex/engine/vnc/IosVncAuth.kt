package com.luminaflex.engine.vnc

internal actual object VncAuth {
    actual fun encryptChallenge(password: String, challenge: ByteArray): ByteArray {
        throw UnsupportedOperationException(
            "VNC password authentication is not yet supported on iOS.",
        )
    }
}