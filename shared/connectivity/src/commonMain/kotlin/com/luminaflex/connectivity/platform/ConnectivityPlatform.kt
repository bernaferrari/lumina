package com.luminaflex.connectivity.platform

/** Whether this platform implements LAN mDNS/Bonjour discovery. */
expect val platformSupportsMdnsDiscovery: Boolean

/** Current local IPv4 addresses, matching the IPv4 endpoints supplied by mDNS. */
internal expect fun localIpv4Addresses(): Set<String>
