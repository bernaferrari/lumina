package com.luminaflex.connectivity.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import com.luminaflex.domain.model.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

private const val SERVICE_TYPE = "_lumina._tcp."

class AndroidNsdDiscovery(
    context: Context,
) : MdnsDiscovery {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null

    override suspend fun discover(): List<DiscoveredHost> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val results = mutableListOf<DiscoveredHost>()
            val discoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("lumina")) return
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = resolved.host?.hostAddress ?: return
                            val id = resolved.serviceName.substringBefore('.')
                            results += DiscoveredHost(
                                id = id,
                                name = resolved.serviceName,
                                address = host,
                                port = resolved.port,
                                platform = Platform.ANDROID,
                            )
                        }
                    })
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onDiscoveryStopped(serviceType: String) {
                    if (continuation.isActive) continuation.resume(results.distinctBy { it.id })
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (continuation.isActive) continuation.resume(emptyList())
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    if (continuation.isActive) continuation.resume(results.distinctBy { it.id })
                }
            }

            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }, 2_500)
            continuation.invokeOnCancellation {
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
        }
    }

    override suspend fun advertise(hostId: String, name: String, port: Int) = withContext(Dispatchers.Main) {
        stopAdvertising()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = hostId
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override suspend fun stopAdvertising() = withContext(Dispatchers.Main) {
        registrationListener?.let { listener ->
            runCatching { nsdManager.unregisterService(listener) }
        }
        registrationListener = null
    }
}