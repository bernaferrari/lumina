package com.luminaflex.engine.vnc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

actual class TcpSocket actual constructor() {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    actual val isConnected: Boolean
        get() = socket?.isConnected == true && socket?.isClosed == false

    actual suspend fun connect(host: String, port: Int, timeoutMs: Int) = withContext(Dispatchers.IO) {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
    }

    actual suspend fun readFully(buffer: ByteArray, offset: Int, length: Int) = withContext(Dispatchers.IO) {
        val stream = input ?: error("Socket not connected")
        var read = 0
        while (read < length) {
            val chunk = stream.read(buffer, offset + read, length - read)
            if (chunk < 0) error("VNC socket closed while reading")
            read += chunk
        }
    }

    actual suspend fun write(buffer: ByteArray, offset: Int, length: Int) = withContext(Dispatchers.IO) {
        val stream = output ?: error("Socket not connected")
        stream.write(buffer, offset, length)
        stream.flush()
    }

    actual fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}