package com.luminaflex.engine.vnc

internal const val RFB_VERSION = "RFB 003.008\n"
internal const val VNC_DEFAULT_PORT = 5900
internal const val LUMINA_DEFAULT_PORT = 4433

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

/** Maps a VNC host address to the Lumina QUIC side channel on the same machine. */
internal fun resolveLuminaQuicAddress(vncHostAddress: String?, luminaPort: Int = LUMINA_DEFAULT_PORT): String? {
    val endpoint = parseVncEndpoint(vncHostAddress) ?: return null
    return "${endpoint.host}:$luminaPort"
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