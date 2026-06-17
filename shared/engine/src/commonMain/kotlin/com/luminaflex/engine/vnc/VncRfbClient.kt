package com.luminaflex.engine.vnc

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
internal const val RFB_VERSION = "RFB 003.008\n"
internal const val VNC_DEFAULT_PORT = 5900

internal const val SECURITY_NONE = 1
internal const val SECURITY_VNC_AUTH = 2

data class VncEndpoint(
    val host: String,
    val port: Int = VNC_DEFAULT_PORT,
    val password: String? = null,
)

internal data class RfbPixelFormat(
    val bitsPerPixel: Int,
    val depth: Int,
    val bigEndian: Boolean,
    val trueColor: Boolean,
    val redMax: Int,
    val greenMax: Int,
    val blueMax: Int,
    val redShift: Int,
    val greenShift: Int,
    val blueShift: Int,
) {
    companion object {
        val RGBA_32 = RfbPixelFormat(
            bitsPerPixel = 32,
            depth = 24,
            bigEndian = false,
            trueColor = true,
            redMax = 255,
            greenMax = 255,
            blueMax = 255,
            redShift = 16,
            greenShift = 8,
            blueShift = 0,
        )
    }
}

internal data class RfbServerInfo(
    val width: Int,
    val height: Int,
    val pixelFormat: RfbPixelFormat,
    val name: String,
)

/** Parses `vnc://host:5900`, `password@host`, or `host:5900` (default port 5900). */
internal fun parseVncEndpoint(raw: String?, defaultPort: Int = VNC_DEFAULT_PORT): VncEndpoint? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null

    var password: String? = null
    var endpoint = trimmed
    if (endpoint.startsWith("vnc://", ignoreCase = true)) {
        endpoint = endpoint.substring(6)
    }

    val atIndex = endpoint.lastIndexOf('@')
    if (atIndex > 0) {
        password = endpoint.substring(0, atIndex)
        endpoint = endpoint.substring(atIndex + 1)
    }

    val colonIndex = endpoint.lastIndexOf(':')
    if (colonIndex <= 0 || colonIndex == endpoint.length - 1) {
        return VncEndpoint(host = endpoint, port = defaultPort, password = password)
    }

    val host = endpoint.substring(0, colonIndex)
    val port = endpoint.substring(colonIndex + 1).toIntOrNull() ?: return null
    return VncEndpoint(host = host, port = port, password = password)
}

internal fun parseRfbPixelFormat(bytes: ByteArray, offset: Int = 0): RfbPixelFormat {
    require(bytes.size >= offset + 16) { "Pixel format requires 16 bytes" }
    return RfbPixelFormat(
        bitsPerPixel = bytes[offset].toInt() and 0xFF,
        depth = bytes[offset + 1].toInt() and 0xFF,
        bigEndian = bytes[offset + 2].toInt() and 0xFF != 0,
        trueColor = bytes[offset + 3].toInt() and 0xFF != 0,
        redMax = readUInt16BE(bytes, offset + 4),
        greenMax = readUInt16BE(bytes, offset + 6),
        blueMax = readUInt16BE(bytes, offset + 8),
        redShift = bytes[offset + 10].toInt() and 0xFF,
        greenShift = bytes[offset + 11].toInt() and 0xFF,
        blueShift = bytes[offset + 12].toInt() and 0xFF,
    )
}

internal fun parseServerInit(payload: ByteArray): RfbServerInfo {
    require(payload.size >= 24) { "ServerInit requires at least 24 bytes" }
    val width = readUInt16BE(payload, 0)
    val height = readUInt16BE(payload, 2)
    val pixelFormat = parseRfbPixelFormat(payload, 4)
    val nameLength = readUInt32BE(payload, 20)
    require(payload.size >= 24 + nameLength) { "ServerInit name truncated" }
    val name = payload.decodeToString(24, 24 + nameLength)
    return RfbServerInfo(width, height, pixelFormat, name)
}

internal fun readUInt16BE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

internal fun readUInt32BE(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

internal fun writeUInt16BE(value: Int): ByteArray =
    byteArrayOf((value shr 8).toByte(), value.toByte())

internal fun writeUInt32BE(value: Int): ByteArray =
    byteArrayOf(
        (value shr 24).toByte(),
        (value shr 16).toByte(),
        (value shr 8).toByte(),
        value.toByte(),
    )

class VncRfbClient(
    private val socket: TcpSocket = TcpSocket(),
    private val password: String? = null,
) {
    private val io = Mutex()
    private var serverInfo: RfbServerInfo? = null
    private var pixelFormat: RfbPixelFormat = RfbPixelFormat.RGBA_32
    val desktopName: String get() = serverInfo?.name.orEmpty()
    private var framebuffer = ByteArray(0)
    private var buttonMask = 0

    val width: Int get() = serverInfo?.width ?: 0
    val height: Int get() = serverInfo?.height ?: 0

    suspend fun connect(endpoint: VncEndpoint) {
        socket.connect(endpoint.host, endpoint.port)
        handshake(endpoint.password ?: password)
    }

    fun close() = socket.close()

    suspend fun requestFramebufferUpdate(incremental: Boolean = false) = io.withLock {
        val msg = ByteArray(10)
        msg[0] = 3
        msg[1] = if (incremental) 1 else 0
        writeUInt16BE(0).copyInto(msg, 2)
        writeUInt16BE(0).copyInto(msg, 4)
        val info = serverInfo ?: error("Not connected")
        writeUInt16BE(info.width).copyInto(msg, 6)
        writeUInt16BE(info.height).copyInto(msg, 8)
        socket.write(msg)
    }

    suspend fun sendPointerEvent(x: Int, y: Int, buttons: Int) = io.withLock {
        buttonMask = buttons
        val msg = byteArrayOf(5, buttons.toByte(), 0, 0)
        val payload = writeUInt16BE(x.coerceIn(0, width)) + writeUInt16BE(y.coerceIn(0, height))
        socket.write(msg + payload)
    }

    suspend fun sendKeyEvent(keySym: Int, pressed: Boolean) = io.withLock {
        val msg = ByteArray(8)
        msg[0] = 4
        msg[1] = if (pressed) 1 else 0
        writeUInt32BE(keySym).copyInto(msg, 4)
        socket.write(msg)
    }

    suspend fun sendClientCutText(text: String) = io.withLock {
        socket.write(encodeClientCutText(text))
    }

    suspend fun readServerMessage(
        onFrame: (ByteArray, Int, Int) -> Unit,
        onClipboard: (String) -> Unit = {},
    ): Boolean = io.withLock {
        val header = ByteArray(1)
        socket.readFully(header)
        when (header[0].toInt() and 0xFF) {
            0 -> handleFramebufferUpdate(onFrame)
            1 -> skipColorMapEntries()
            2 -> Unit // bell
            3 -> readServerCutText()?.let(onClipboard)
            else -> error("Unknown RFB server message ${header[0]}")
        }
        true
    }

    fun copyFramebufferRgba(): ByteArray {
        val info = serverInfo ?: return ByteArray(0)
        val rgba = ByteArray(info.width * info.height * 4)
        val bpp = pixelFormat.bitsPerPixel
        val stride = info.width * bpp
        for (y in 0 until info.height) {
            for (x in 0 until info.width) {
                val offset = y * stride + x * bpp
                val pixel = readPixel(framebuffer, offset, pixelFormat)
                val out = (y * info.width + x) * 4
                rgba[out] = pixel[0]
                rgba[out + 1] = pixel[1]
                rgba[out + 2] = pixel[2]
                rgba[out + 3] = 255.toByte()
            }
        }
        return rgba
    }

    private suspend fun handshake(password: String?) {
        val serverVersion = ByteArray(12)
        socket.readFully(serverVersion)
        val version = serverVersion.decodeToString()
        check(version.startsWith("RFB ")) { "Invalid RFB version: $version" }
        socket.write(RFB_VERSION.encodeToByteArray())
        negotiateSecurity(password)
        socket.write(byteArrayOf(1)) // shared desktop
        val init = ByteArray(24)
        socket.readFully(init)
        val nameLength = readUInt32BE(init, 20)
        val nameBytes = ByteArray(nameLength)
        socket.readFully(nameBytes)
        val payload = init + nameBytes
        serverInfo = parseServerInit(payload)
        pixelFormat = serverInfo!!.pixelFormat
        framebuffer = ByteArray(serverInfo!!.width * serverInfo!!.height * pixelFormat.bitsPerPixel)
        setPixelFormat(RfbPixelFormat.RGBA_32)
        setEncodings(listOf(0))
    }

    private suspend fun negotiateSecurity(password: String?) {
        val countBuf = ByteArray(1)
        socket.readFully(countBuf)
        val count = countBuf[0].toInt() and 0xFF
        check(count > 0) { "Server rejected all security types" }
        val types = ByteArray(count)
        socket.readFully(types)
        val available = types.map { it.toInt() and 0xFF }
        val selected = when {
            SECURITY_NONE in available -> SECURITY_NONE
            SECURITY_VNC_AUTH in available -> SECURITY_VNC_AUTH
            else -> error("Unsupported VNC security types: $available")
        }
        socket.write(byteArrayOf(selected.toByte()))
        when (selected) {
            SECURITY_NONE -> verifySecurityResult()
            SECURITY_VNC_AUTH -> {
                val challenge = ByteArray(16)
                socket.readFully(challenge)
                val response = VncAuth.encryptChallenge(password.orEmpty(), challenge)
                socket.write(response)
                verifySecurityResult()
            }
        }
    }

    private suspend fun verifySecurityResult() {
        val result = ByteArray(4)
        socket.readFully(result)
        val status = readUInt32BE(result, 0)
        if (status != 0) {
            val reason = readSecurityReason()
            error("VNC authentication failed: $reason")
        }
    }

    private suspend fun readSecurityReason(): String {
        val lenBuf = ByteArray(4)
        socket.readFully(lenBuf)
        val length = readUInt32BE(lenBuf, 0)
        if (length <= 0) return "unknown"
        val bytes = ByteArray(length)
        socket.readFully(bytes)
        return bytes.decodeToString()
    }

    private suspend fun setPixelFormat(format: RfbPixelFormat) {
        val msg = ByteArray(20)
        msg[0] = 0
        writePixelFormat(msg, 4, format)
        socket.write(msg)
        pixelFormat = format
    }

    private suspend fun setEncodings(encodings: List<Int>) {
        val msg = ByteArray(4 + encodings.size * 4)
        msg[0] = 2
        writeUInt16BE(encodings.size).copyInto(msg, 2)
        encodings.forEachIndexed { index, encoding ->
            writeUInt32BE(encoding).copyInto(msg, 4 + index * 4)
        }
        socket.write(msg)
    }

    private suspend fun handleFramebufferUpdate(onFrame: (ByteArray, Int, Int) -> Unit) {
        val header = ByteArray(3)
        socket.readFully(header)
        val rectCount = readUInt16BE(header, 1)
        repeat(rectCount) {
            val rect = ByteArray(12)
            socket.readFully(rect)
            val x = readUInt16BE(rect, 0)
            val y = readUInt16BE(rect, 2)
            val w = readUInt16BE(rect, 4)
            val h = readUInt16BE(rect, 6)
            val encoding = readUInt32BE(rect, 8)
            check(encoding == 0) { "Unsupported VNC encoding $encoding (only Raw)" }
            val bytes = w * h * pixelFormat.bitsPerPixel
            val raw = ByteArray(bytes)
            socket.readFully(raw)
            blitRaw(x, y, w, h, raw)
            onFrame(framebuffer, serverInfo!!.width, serverInfo!!.height)
        }
    }

    private fun blitRaw(x: Int, y: Int, w: Int, h: Int, raw: ByteArray) {
        val bpp = pixelFormat.bitsPerPixel
        val stride = serverInfo!!.width * bpp
        for (row in 0 until h) {
            val src = row * w * bpp
            val dst = (y + row) * stride + x * bpp
            raw.copyInto(framebuffer, dst, src, src + w * bpp)
        }
    }

    private suspend fun skipColorMapEntries() {
        val header = ByteArray(5)
        socket.readFully(header)
        val count = readUInt16BE(header, 3)
        socket.readFully(ByteArray(count * 6))
    }

    private suspend fun readServerCutText(): String? {
        val header = ByteArray(7)
        socket.readFully(header)
        val length = readUInt32BE(header, 3)
        if (length <= 0) return null
        val bytes = ByteArray(length)
        socket.readFully(bytes)
        return decodeRfbCutText(bytes)
    }
}

/** RFB ClientCutText (type 6) — viewer sends clipboard to server. */
internal fun encodeClientCutText(text: String): ByteArray {
    val bytes = text.encodeToByteArray()
    val msg = ByteArray(8 + bytes.size)
    msg[0] = 6
    writeUInt32BE(bytes.size).copyInto(msg, 4)
    bytes.copyInto(msg, 8)
    return msg
}

/** Parses ServerCutText body bytes (after the 7-byte header). */
internal fun decodeRfbCutText(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val trimmed = if (bytes.last() == 0.toByte()) bytes.copyOf(bytes.size - 1) else bytes
    return trimmed.decodeToString()
}

private fun writePixelFormat(buffer: ByteArray, offset: Int, format: RfbPixelFormat) {
    buffer[offset] = format.bitsPerPixel.toByte()
    buffer[offset + 1] = format.depth.toByte()
    buffer[offset + 2] = if (format.bigEndian) 1 else 0
    buffer[offset + 3] = if (format.trueColor) 1 else 0
    writeUInt16BE(format.redMax).copyInto(buffer, offset + 4)
    writeUInt16BE(format.greenMax).copyInto(buffer, offset + 6)
    writeUInt16BE(format.blueMax).copyInto(buffer, offset + 8)
    buffer[offset + 10] = format.redShift.toByte()
    buffer[offset + 11] = format.greenShift.toByte()
    buffer[offset + 12] = format.blueShift.toByte()
}

private fun readPixel(data: ByteArray, offset: Int, format: RfbPixelFormat): ByteArray {
    val value = when (format.bitsPerPixel) {
        32 -> if (format.bigEndian) readUInt32BE(data, offset) else readUInt32LE(data, offset)
        16 -> readUInt16BE(data, offset)
        8 -> data[offset].toInt() and 0xFF
        else -> error("Unsupported bpp ${format.bitsPerPixel}")
    }
    val r = scaleChannel((value shr format.redShift) and format.redMax, format.redMax)
    val g = scaleChannel((value shr format.greenShift) and format.greenMax, format.greenMax)
    val b = scaleChannel((value shr format.blueShift) and format.blueMax, format.blueMax)
    return byteArrayOf(r.toByte(), g.toByte(), b.toByte())
}

private fun readUInt32LE(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun scaleChannel(value: Int, max: Int): Int =
    if (max == 0) 0 else ((value * 255.0) / max).toInt().coerceIn(0, 255)