package com.luminaflex.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

internal actual suspend fun sendUdp(packet: ByteArray, host: String, port: Int) {
    withContext(Dispatchers.IO) {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            val address = InetAddress.getByName(host)
            val datagram = DatagramPacket(packet, packet.size, address, port)
            socket.send(datagram)
        }
    }
}
