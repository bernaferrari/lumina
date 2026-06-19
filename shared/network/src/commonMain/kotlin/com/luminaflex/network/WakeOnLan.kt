package com.luminaflex.network

/**
 * Sends a Wake-on-LAN magic packet to wake a sleeping machine on the LAN.
 */
object WakeOnLan {
    suspend fun send(
        macAddress: String,
        broadcastAddress: String = "255.255.255.255",
        port: Int = 9,
    ): Result<Unit> = runCatching {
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
        val normalized = macAddress.trim()
            .replace('-', ':')
            .replace('.', ':')
            .lowercase()
        val parts = normalized.split(':').filter { it.isNotEmpty() }
        require(parts.size == 6) { "MAC address must contain 6 octets" }
        return ByteArray(6) { index ->
            parts[index].toInt(16).toByte()
        }
    }
}

internal expect suspend fun sendUdp(packet: ByteArray, host: String, port: Int)