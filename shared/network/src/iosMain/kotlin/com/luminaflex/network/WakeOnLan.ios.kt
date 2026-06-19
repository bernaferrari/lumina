package com.luminaflex.network

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.AF_INET
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.inet_addr
import platform.posix.sendto
import platform.posix.socket
import platform.posix.sockaddr_in
import platform.posix.memset

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun sendUdp(packet: ByteArray, host: String, port: Int) {
    withContext(Dispatchers.Default) {
        val fd = socket(AF_INET.toInt(), SOCK_DGRAM, 0)
        if (fd < 0) error("Failed to open UDP socket")
        try {
            val addr = sockaddr_in()
            memset(addr.ptr, 0, sizeOf<sockaddr_in>().toULong())
            addr.sin_family = AF_INET.toUShort()
            addr.sin_port = ((port and 0xFFFF) shl 8 or (port ushr 8)).toUShort()
            addr.sin_addr.s_addr = inet_addr(host)
            packet.usePinned { pinned ->
                val sent = sendto(
                    fd,
                    pinned.addressOf(0),
                    packet.size.toULong(),
                    0u,
                    addr.ptr.reinterpret(),
                    sizeOf<sockaddr_in>().toUInt(),
                )
                if (sent < 0) error("Failed to send Wake-on-LAN packet")
            }
        } finally {
            close(fd)
        }
    }
}