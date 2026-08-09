package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.model.Platform

interface MdnsDiscovery {
    suspend fun discover(): List<DiscoveredHost>

    suspend fun advertise(hostId: String, name: String, port: Int)

    suspend fun stopAdvertising()
}

/**
 * A host (or VNC server) discovered on the local network via mDNS.
 *
 * [certFingerprint], when present, is the advertised TLS certificate SHA-256
 * fingerprint. Callers MUST verify/pin it (the cert TOFU store pins on connect)
 * before trusting the host — the advertised id/name are unauthenticated and a
 * local attacker can spoof them. The field is optional and not yet plumbed
 * through the FFI bridge, so it defaults to null (no behavior change until the
 * Rust `DiscoveredHost.cert_fingerprint` is exposed via UniFFI).
 */
data class DiscoveredHost(
    val id: String,
    val name: String,
    val address: String,
    val port: Int,
    val platform: Platform,
    val certFingerprint: String? = null,
)
