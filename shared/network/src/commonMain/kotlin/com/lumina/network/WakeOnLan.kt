package com.lumina.network

import com.lumina.domain.coroutines.suspendRunCatching

/**
 * Sends a Wake-on-LAN magic packet to wake a sleeping machine on the LAN.
 */
object WakeOnLan {
    suspend fun send(macAddress: String, broadcastAddress: String = "255.255.255.255", port: Int = 9): Result<Unit> = suspendRunCatching {
        val packet = buildMagicPacket(macAddress)
        sendUdp(packet, broadcastAddress, port)
    }

    fun buildMagicPacket(macAddress: String): ByteArray {
        val mac = parseMacAddress(macAddress)
        val packet = ByteArray(6 + mac.size * 16)
        packet.fill(0xFF.toByte(), 0, 6)
        repeat(16) { index ->
            mac.copyInto(packet, destinationOffset = 6 + index * mac.size)
        }
        return packet
    }

    internal fun parseMacAddress(macAddress: String): ByteArray {
        val normalized =
            macAddress
                .trim()
                .replace('-', ':')
                .replace('.', ':')
                .lowercase()
        val parts = normalized.split(':').filter { it.isNotEmpty() }
        require(parts.size == 6) { "MAC address must contain 6 octets" }
        return ByteArray(6) { index ->
            val octet = parts[index]
            // Strict two-hex-digit octets in 00–ff. Loose parsing (toInt(16).toByte())
            // silently truncated out-of-range values like "1ff" → 0xff, which would
            // wake the wrong machine or none at all.
            require(octet.length == 2 && octet.all { it.isHex() }) {
                "MAC octet '$octet' must be two hex digits (00–ff)"
            }
            octet.toInt(16).toByte()
        }
    }
}

private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f'

internal expect suspend fun sendUdp(packet: ByteArray, host: String, port: Int)
