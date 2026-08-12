package com.luminaflex.connectivity.rdp

import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import org.koin.core.annotation.Factory

@Factory
class RdpMachineStore(private val sessionRepository: SessionRepository, private val hostRepository: HostRepository) {
    suspend fun loadMachines(): List<RdpMachine> = sessionRepository
        .getProfiles()
        .mapNotNull { it.toRdpMachine() }
        .sortedBy { it.name.lowercase() }

    suspend fun saveMachine(machine: RdpMachine) {
        val profile = machine.toConnectionProfile().withoutInlineSshPassword()
        sessionRepository.saveProfile(profile)
        hostRepository.upsertHost(machine.toRemoteHost())
    }

    suspend fun deleteMachine(id: String) {
        val profile = sessionRepository.getProfiles().find { it.id == id }
        sessionRepository.deleteProfile(id)
        profile?.hostId?.let { hostRepository.removeHost(it) }
    }

    suspend fun profileForHostId(hostId: String): ConnectionProfile? = sessionRepository.getProfiles().find { it.hostId == hostId }
        ?: sessionRepository.getProfiles().find { it.id == hostId }
}

private fun ConnectionProfile.withoutInlineSshPassword(): ConnectionProfile = copy(sshTunnel = sshTunnel?.copy(password = null))

fun ConnectionProfile.toRdpMachine(): RdpMachine? {
    if (preferredTransport != TransportType.RDP && !isRdpHostId(hostId)) return null
    val endpoint = hostId.removePrefix("rdp://").removePrefix("RDP://")
    val parsed = parseHostPort(endpoint, RDP_DEFAULT_PORT)
    return RdpMachine(
        id = id,
        name = name,
        host = parsed?.host ?: endpoint.substringBeforeLast(':'),
        port = resolveRdpPort(this, hostId),
        username = rdpUsername.orEmpty(),
        domain = rdpDomain,
        wakeMacAddress = wakeMacAddress,
        sshTunnel = sshTunnel?.copy(password = null),
    )
}

fun RdpMachine.toRemoteHost(): RemoteHost = RemoteHost(
    id = hostEndpointId(),
    displayName = name,
    platform = Platform.WINDOWS,
    online = false,
    capabilities = Capability(transport = TransportType.RDP),
    address = host,
    port = port,
    path = ConnectivityPath.PRECONNECT,
)

fun newRdpMachineId(): String = "rdp_${kotlin.random.Random.nextLong().toString(36)}"
