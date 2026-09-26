package com.lumina.connectivity.platform

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.INET_ADDRSTRLEN
import platform.posix.sockaddr_in

actual val platformSupportsMdnsDiscovery: Boolean = true

@OptIn(ExperimentalForeignApi::class)
internal actual fun localIpv4Addresses(): Set<String> = memScoped {
    val interfaces = alloc<CPointerVar<ifaddrs>>()
    if (getifaddrs(interfaces.ptr) != 0) return@memScoped emptySet()
    try {
        val addresses = mutableSetOf<String>()
        val buffer = allocArray<ByteVar>(INET_ADDRSTRLEN)
        var current = interfaces.value
        while (current != null) {
            val address = current.pointed.ifa_addr
            if (address != null && address.pointed.sa_family.toInt() == AF_INET) {
                val ipv4 = address.reinterpret<sockaddr_in>()
                inet_ntop(AF_INET, ipv4.pointed.sin_addr.ptr, buffer, INET_ADDRSTRLEN.toUInt())
                    ?.toKString()?.let(addresses::add)
            }
            current = current.pointed.ifa_next
        }
        addresses
    } finally {
        freeifaddrs(interfaces.value)
    }
}
