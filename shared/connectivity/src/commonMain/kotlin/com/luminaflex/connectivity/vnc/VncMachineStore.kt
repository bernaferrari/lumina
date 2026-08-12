package com.luminaflex.connectivity.vnc

import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import org.koin.core.annotation.Factory

@Factory
class VncMachineStore(private val sessionRepository: SessionRepository, private val hostRepository: HostRepository) {
    suspend fun loadMachines(): List<VncMachine> = sessionRepository
        .getProfiles()
        .mapNotNull { it.toVncMachine() }
        .sortedBy { it.name.lowercase() }

    suspend fun saveMachine(machine: VncMachine) {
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

fun ConnectionProfile.toVncMachine(): VncMachine? {
    if (preferredTransport != TransportType.VNC && !isVncHostId(hostId)) return null
    val endpoint = hostId.removePrefix("vnc://").removePrefix("VNC://")
    val parsed = parseHostPort(endpoint, VNC_DEFAULT_PORT)
    return VncMachine(
        id = id,
        name = name,
        host = parsed?.host ?: endpoint.substringBeforeLast(':'),
        port = resolveVncPort(this, hostId),
        authMode = vncAuthMode,
        username = vncUsername,
        useTls = useTls,
        sshTunnel = sshTunnel?.copy(password = null),
        wakeMacAddress = wakeMacAddress,
    )
}

fun VncMachine.toRemoteHost(): RemoteHost = RemoteHost(
    id = hostEndpointId(),
    displayName = name,
    platform = Platform.MACOS,
    online = false,
    capabilities = Capability(transport = TransportType.VNC),
    address = host,
    port = port,
    path = ConnectivityPath.PRECONNECT,
)

fun newVncMachineId(): String = "vnc_${kotlin.random.Random.nextLong().toString(36)}"
