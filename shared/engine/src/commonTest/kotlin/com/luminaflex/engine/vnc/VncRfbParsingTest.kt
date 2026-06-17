package com.luminaflex.engine.vnc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class VncRfbParsingTest {

    @Test
    fun parseVncEndpoint_stripsSchemeAndUsesDefaultPort() {
        val endpoint = parseVncEndpoint("vnc://192.168.0.10")
        assertNotNull(endpoint)
        assertEquals("192.168.0.10", endpoint.host)
        assertEquals(VNC_DEFAULT_PORT, endpoint.port)
        assertNull(endpoint.password)
    }

    @Test
    fun parseVncEndpoint_parsesHostPortAndPassword() {
        val endpoint = parseVncEndpoint("secret@10.0.0.5:5901")
        assertNotNull(endpoint)
        assertEquals("secret", endpoint.password)
        assertEquals("10.0.0.5", endpoint.host)
        assertEquals(5901, endpoint.port)
    }

    @Test
    fun parseServerInit_readsGeometryNameAndPixelFormat() {
        val payload = ByteArray(24 + 7)
        writeUInt16BE(1024).copyInto(payload, 0)
        writeUInt16BE(768).copyInto(payload, 2)
        writePixelFormatForTest(payload, 4, RfbPixelFormat.RGBA_32)
        writeUInt32BE(7).copyInto(payload, 20)
        "desktop".encodeToByteArray().copyInto(payload, 24)

        val info = parseServerInit(payload)
        assertEquals(1024, info.width)
        assertEquals(768, info.height)
        assertEquals("desktop", info.name)
        assertEquals(32, info.pixelFormat.bitsPerPixel)
        assertEquals(16, info.pixelFormat.redShift)
    }

    @Test
    fun parseRfbPixelFormat_readsBigEndianFlag() {
        val bytes = ByteArray(16)
        bytes[0] = 16
        bytes[1] = 16
        bytes[2] = 1
        bytes[3] = 1
        writeUInt16BE(31).copyInto(bytes, 4)
        writeUInt16BE(63).copyInto(bytes, 6)
        writeUInt16BE(31).copyInto(bytes, 8)
        bytes[10] = 11
        bytes[11] = 5
        bytes[12] = 0

        val format = parseRfbPixelFormat(bytes)
        assertEquals(16, format.bitsPerPixel)
        assertEquals(true, format.bigEndian)
        assertEquals(11, format.redShift)
    }

    @Test
    fun encodeClientCutText_writesRfbMessageTypeSix() {
        val encoded = encodeClientCutText("hello")
        assertEquals(6, encoded[0].toInt() and 0xFF)
        assertEquals(5, readUInt32BE(encoded, 4))
        assertEquals("hello", encoded.decodeToString(8, 8 + 5))
    }

    @Test
    fun decodeRfbCutText_stripsTrailingNull() {
        val bytes = "remote text\u0000".encodeToByteArray()
        assertEquals("remote text", decodeRfbCutText(bytes))
    }

    @Test
    fun vncAuth_encryptsKnownChallenge() {
        val challenge = byteArrayOf(
            0x47, 0x2b, 0x5e, 0x2a, 0x45, 0x1e, 0x3b, 0x0d,
            0x2e, 0x5a, 0x4f, 0x3c, 0x5f, 0x2d, 0x3e, 0x1f,
        )
        val response = VncAuth.encryptChallenge("password", challenge)
        val expected = byteArrayOf(
            0xdf.toByte(), 0xf7.toByte(), 0x33, 0xac.toByte(), 0x17, 0x29, 0x1f, 0x2e,
            0x9e.toByte(), 0xd0.toByte(), 0xea.toByte(), 0x84.toByte(), 0x60, 0xc8.toByte(), 0xaa.toByte(), 0x62,
        )
        assertEquals(expected.toList(), response.toList())
    }
}

private fun writePixelFormatForTest(buffer: ByteArray, offset: Int, format: RfbPixelFormat) {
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