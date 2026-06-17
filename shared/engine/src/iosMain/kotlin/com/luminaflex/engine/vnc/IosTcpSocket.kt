package com.luminaflex.engine.vnc

actual class TcpSocket actual constructor() {
    actual val isConnected: Boolean = false

    actual suspend fun connect(host: String, port: Int, timeoutMs: Int) {
        throw UnsupportedOperationException(
            "VNC TCP sockets are not yet supported on iOS. Use Lumina QUIC transport or connect from desktop/Android.",
        )
    }

    actual suspend fun readFully(buffer: ByteArray, offset: Int, length: Int) {
        throw UnsupportedOperationException("VNC TCP sockets are not yet supported on iOS.")
    }

    actual suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        throw UnsupportedOperationException("VNC TCP sockets are not yet supported on iOS.")
    }

    actual fun close() = Unit
}