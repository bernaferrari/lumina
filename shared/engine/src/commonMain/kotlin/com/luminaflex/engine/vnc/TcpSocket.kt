package com.luminaflex.engine.vnc

/**
 * Platform TCP stream used by the RFB client.
 * JVM/Android/desktop use [java.net.Socket]; iOS is not yet supported.
 */
expect class TcpSocket() {
    val isConnected: Boolean
    suspend fun connect(host: String, port: Int, timeoutMs: Int = 15_000)
    suspend fun readFully(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size)
    suspend fun write(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size)
    fun close()
}