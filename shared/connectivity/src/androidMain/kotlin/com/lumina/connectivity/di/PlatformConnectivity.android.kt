package com.lumina.connectivity.di

import android.content.Context
import android.net.wifi.WifiManager
import com.lumina.connectivity.discovery.DiscoveredHost
import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.RustMdnsDiscovery
import org.koin.core.context.GlobalContext

actual fun createMdnsDiscovery(): MdnsDiscovery {
    val backend = RustMdnsDiscovery()
    return object : MdnsDiscovery by backend {
        override suspend fun discover(): List<DiscoveredHost> = withDiscoveryMulticast { backend.discover() }
    }
}

// Both native and VNC discovery listen for mDNS replies on raw multicast sockets.
// Give each concurrent scan its own lock and restore Wi-Fi filtering as soon as it ends.
internal suspend fun <T> withDiscoveryMulticast(
    acquire: () -> AutoCloseable? = ::acquireMulticastLock,
    scan: suspend () -> T,
): T = acquire().use { scan() }

private fun acquireMulticastLock(): AutoCloseable? {
    val context = GlobalContext.getOrNull()?.getOrNull<Context>()?.applicationContext ?: return null
    val wifi = context.getSystemService(WifiManager::class.java) ?: return null
    return try {
        val lock = wifi.createMulticastLock("Lumina:discovery")
        lock.acquire()
        AutoCloseable { lock.release() }
    } catch (_: SecurityException) {
        // A restricted device may still discover peers over Ethernet.
        null
    }
}
