package com.lumina.connectivity.discovery

/**
 * Scans the local network for VNC servers. The seam mirrors [MdnsDiscovery] so
 * [com.lumina.connectivity.DefaultConnectivityManager] stays free of engine FFI
 * imports; the Rust-backed adapter performs the actual scan.
 */
fun interface VncDiscovery {
    suspend fun discover(): List<DiscoveredHost>
}
