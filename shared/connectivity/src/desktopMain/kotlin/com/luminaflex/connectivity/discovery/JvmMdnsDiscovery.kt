package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.model.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

private const val SERVICE_TYPE = "_lumina._tcp.local."

class JvmMdnsDiscovery : MdnsDiscovery {
    private var jmdns: JmDNS? = null
    private var registeredInfo: ServiceInfo? = null

    override suspend fun discover(): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        val localJmdns = JmDNS.create()
        val results = mutableListOf<DiscoveredHost>()
        val listener = object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                event.dns.requestServiceInfo(event.type, event.name, true)
            }

            override fun serviceRemoved(event: ServiceEvent) = Unit

            override fun serviceResolved(event: ServiceEvent) {
                val info = event.info ?: return
                val address = info.inet4Addresses.firstOrNull()?.hostAddress ?: return
                val id = info.getPropertyString("id") ?: info.name.substringBefore('.')
                val platformName = info.getPropertyString("platform") ?: Platform.LINUX.name
                val platform = runCatching { Platform.valueOf(platformName.uppercase()) }
                    .getOrDefault(Platform.LINUX)
                results += DiscoveredHost(
                    id = id,
                    name = info.getPropertyString("name") ?: info.name,
                    address = address,
                    port = info.port,
                    platform = platform,
                )
            }
        }

        localJmdns.addServiceListener(SERVICE_TYPE, listener)
        Thread.sleep(2_500)
        localJmdns.removeServiceListener(SERVICE_TYPE, listener)
        localJmdns.close()
        results.distinctBy { it.id }
    }

    override suspend fun advertise(hostId: String, name: String, port: Int) = withContext(Dispatchers.IO) {
        stopAdvertising()
        val local = JmDNS.create(Inet4Address.getLocalHost())
        jmdns = local
        val info = ServiceInfo.create(
            SERVICE_TYPE,
            "$hostId._lumina._tcp.local.",
            port,
            0,
            0,
            mapOf(
                "id" to hostId,
                "name" to name,
                "platform" to currentPlatform().name,
            ),
        )
        registeredInfo = info
        local.registerService(info)
    }

    override suspend fun stopAdvertising() = withContext(Dispatchers.IO) {
        registeredInfo?.let { info -> jmdns?.unregisterService(info) }
        registeredInfo = null
        jmdns?.close()
        jmdns = null
    }

    private fun currentPlatform(): Platform {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.contains("mac") -> Platform.MACOS
            os.contains("win") -> Platform.WINDOWS
            else -> Platform.LINUX
        }
    }
}