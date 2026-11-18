package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.vnc.toVncMachine
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.repository.UnreadableSavedProfile
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_removed
import com.lumina.ui.res.msg_removed_from_my_computers
import com.lumina.ui.res.msg_saved
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeState
import org.orbitmvi.orbit.OrbitContainerHost

/**
 * Machine CRUD (VNC/RDP save + delete) and saved-host removal, extracted from
 * [com.lumina.ui.viewmodel.HomeViewModel] after the session-side controller
 * pattern. The VM remains the single Orbit source of truth for [HomeState];
 * this coordinator mutates it through the shared [OrbitContainerHost]. Persistence
 * and credential cleanup stay in [HomeConnectCoordinator]; this layer refreshes
 * the machine lists and posts the user-visible confirmations.
 */
class HomeMachinesCoordinator(
    private val host: OrbitContainerHost<HomeState, HomeState, HomeSideEffect>,
    private val homeConnect: HomeConnectCoordinator,
    private val sessionRepository: SessionRepository,
    private val rdpMachineStore: RdpMachineStore,
    private val rediscoverHosts: () -> Unit,
) {
    suspend fun saveVncMachine(machine: VncMachine) {
        homeConnect.saveVncMachine(machine)
        host.intent {
            refreshVncMachines()
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, machine.name)))
        }
    }

    fun deleteVncMachine(machine: VncMachine) = host.intent {
        homeConnect.deleteVncMachine(machine)
        refreshVncMachines()
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed, machine.name)))
    }

    suspend fun saveRdpMachine(machine: RdpMachine, password: String?) {
        homeConnect.saveRdpMachine(machine, password)
        host.intent {
            refreshRdpMachines()
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, machine.name)))
        }
    }

    fun deleteRdpMachine(machine: RdpMachine) = host.intent {
        homeConnect.deleteRdpMachine(machine)
        refreshRdpMachines()
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed, machine.name)))
    }

    fun removeSavedHost(hostId: String) = host.intent {
        homeConnect.removeSavedHost(hostId)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed_from_my_computers)))
        rediscoverHosts()
    }

    /** VNC machines are the persisted session profiles that map to one. */
    suspend fun refreshVncMachines() {
        val result = readMachines { loadSavedProfiles() }
        host.intent {
            reduce {
                state.copy(
                    vncMachines = result?.machines ?: state.vncMachines,
                    unreadableSavedProfiles = result?.unreadable ?: state.unreadableSavedProfiles,
                    vncReadFailed = result == null,
                )
            }
        }
    }

    suspend fun refreshRdpMachines() {
        val machines = rdpMachineStore.loadMachines()
        host.intent { reduce { state.copy(rdpMachines = machines, rdpReadFailed = false) } }
    }

    /**
     * The first read at launch: both lists land in one update, together with the fact that
     * they've been read, so Home never shows them half loaded or empty when they aren't.
     */
    suspend fun loadAllMachines() {
        val vnc = readMachines { loadSavedProfiles() }
        val rdp = readMachines { rdpMachineStore.loadMachines() }
        host.intent {
            reduce {
                state.copy(
                    vncMachines = vnc?.machines ?: state.vncMachines,
                    unreadableSavedProfiles = vnc?.unreadable ?: state.unreadableSavedProfiles,
                    rdpMachines = rdp ?: state.rdpMachines,
                    machinesLoaded = true,
                    vncReadFailed = vnc == null,
                    rdpReadFailed = rdp == null,
                )
            }
        }
    }

    private suspend fun <T> readMachines(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun loadSavedProfiles(): SavedProfiles {
        val read = sessionRepository.readSavedProfiles()
        val machines = read.profiles.mapNotNull { it.toVncMachine() }.sortedBy { it.name.lowercase() }
        return SavedProfiles(machines, read.unreadable)
    }

    private data class SavedProfiles(
        val machines: List<VncMachine>,
        val unreadable: List<UnreadableSavedProfile>,
    )
}
