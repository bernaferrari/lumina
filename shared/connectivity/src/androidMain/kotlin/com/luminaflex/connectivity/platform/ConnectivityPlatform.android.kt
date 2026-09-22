package com.luminaflex.connectivity.platform

import java.net.Inet4Address
import java.net.NetworkInterface

actual val platformSupportsMdnsDiscovery: Boolean = true

internal actual fun localIpv4Addresses(): Set<String> = runCatching {
    NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<Inet4Address>()
        .mapNotNull { it.hostAddress }
        .toSet()
}.getOrDefault(emptySet())
