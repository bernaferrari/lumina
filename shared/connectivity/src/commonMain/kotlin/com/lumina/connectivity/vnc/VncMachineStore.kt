package com.lumina.connectivity.vnc

import com.lumina.connectivity.util.parseHostPort
import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import org.koin.core.annotation.Factory

@Factory
class VncMachineStore(
    private val sessionRepository: SessionRepository,
    private val machineLifecycleRepository: MachineLifecycleRepository,
) {
    suspend fun loadMachines(): List<VncMachine> = sessionRepository
        .getProfiles()
        .mapNotNull { it.toVncMachine() }
        .sortedBy { it.name.lowercase() }

    suspend fun saveMachine(machine: VncMachine) {
        machineLifecycleRepository.saveMachineAtomic(
            profile = machine.toConnectionProfile().withoutInlineSshPassword(),
            host = machine.toRemoteHost(),
            sshPassword = machine.sshTunnel?.password?.takeIf { it.isNotBlank() },
        )
    }

    suspend fun deleteMachine(id: String) {
        // Machine ids are profile ids; the cascade is keyed by the profile's host
        // endpoint, so resolve first and fall back to the raw id for stragglers.
        val hostId = machineLifecycleRepository.profileForHostId(id)?.hostId ?: id
        machineLifecycleRepository.deleteMachineCascade(hostId)
    }

    suspend fun profileForHostId(hostId: String): ConnectionProfile? = machineLifecycleRepository.profileForHostId(hostId)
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
        vncTlsFingerprint = vncTlsFingerprint,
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
