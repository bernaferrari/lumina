package com.luminaflex.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.core.annotation.Singleton
import java.net.NetworkInterface

@Singleton
actual class TailscaleProbe actual constructor() {
    actual suspend fun status(): TailscaleStatus = withContext(Dispatchers.IO) {
        val cliStatus = readTailscaleJson()
        if (cliStatus != null) {
            return@withContext cliStatus
        }
        TailscaleStatus(
            available = detectTailscaleInterface(),
            localIp = findTailscaleIpv4(),
        )
    }

    actual suspend fun resolvePeer(hostId: String): String? = withContext(Dispatchers.IO) {
        val tailscaleStatus = status()
        if (!tailscaleStatus.available) return@withContext null

        tailscaleStatus.peers
            .firstOrNull { peer ->
                peer.id.equals(hostId, ignoreCase = true) ||
                    peer.hostName.equals(hostId, ignoreCase = true) ||
                    peer.dnsName?.contains(hostId, ignoreCase = true) == true
            }?.tailscaleIp ?: run {
            if (isTailscaleIp(hostId)) hostId else null
        }
    }

    private fun readTailscaleJson(): TailscaleStatus? {
        val output = runCommand("tailscale", "status", "--json") ?: return null
        return parseTailscaleStatus(output)
    }

    private fun parseTailscaleStatus(json: String): TailscaleStatus? = runCatching {
        val root = Json.parseToJsonElement(json).jsonObject
        val self = root["Self"]?.jsonObject
        val localIp = self?.tailscaleIpv4()
        val peers =
            root["Peer"]
                ?.jsonObject
                .orEmpty()
                .map { (peerId, element) ->
                    val peer = element.jsonObject
                    TailscalePeer(
                        id = peerId,
                        hostName = peer["HostName"]?.jsonPrimitive?.content.orEmpty(),
                        dnsName = peer["DNSName"]?.jsonPrimitive?.content,
                        tailscaleIp = peer.tailscaleIpv4().orEmpty(),
                        online = peer["Online"]?.jsonPrimitive?.booleanOrNull ?: false,
                    )
                }.filter { it.tailscaleIp.isNotBlank() }

        TailscaleStatus(
            available = localIp != null || detectTailscaleInterface(),
            localIp = localIp,
            peers = peers,
        )
    }.getOrNull()

    private fun JsonObject.tailscaleIpv4(): String? {
        val ips = this["TailscaleIPs"]?.jsonArray ?: return null
        return ips
            .firstOrNull { element ->
                val ip = element.jsonPrimitive.content
                isTailscaleIp(ip)
            }?.jsonPrimitive
            ?.content
    }

    private fun detectTailscaleInterface(): Boolean = NetworkInterface.getNetworkInterfaces().toList().any { iface ->
        iface.isUp && (iface.name.startsWith("tailscale") || iface.displayName?.contains("tailscale", true) == true)
    }

    private fun findTailscaleIpv4(): String? = NetworkInterface
        .getNetworkInterfaces()
        .toList()
        .flatMap { it.inetAddresses.toList() }
        .mapNotNull { it.hostAddress }
        .firstOrNull { isTailscaleIp(it) }

    private fun runCommand(vararg args: String): String? = runCatching {
        val process =
            ProcessBuilder(*args)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() == 0) output else null
    }.getOrNull()

    private fun isTailscaleIp(value: String): Boolean {
        if (!value.contains('.')) return false
        val octets = value.split('.')
        if (octets.size != 4) return false
        val first = octets[0].toIntOrNull() ?: return false
        return first == 100
    }
}
