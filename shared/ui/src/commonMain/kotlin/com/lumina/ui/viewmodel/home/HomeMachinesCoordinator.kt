package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.vnc.toVncMachine
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.SessionRepository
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
    fun saveVncMachine(machine: VncMachine) = host.intent {
        homeConnect.saveVncMachine(machine)
        refreshVncMachines()
        reduce { state.copy(addVncMachineSheetVisible = false) }
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, machine.name)))
    }

    fun deleteVncMachine(machine: VncMachine) = host.intent {
        homeConnect.deleteVncMachine(machine)
        refreshVncMachines()
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed, machine.name)))
    }

    fun saveRdpMachine(machine: RdpMachine, password: String?) = host.intent {
        homeConnect.saveRdpMachine(machine, password)
        refreshRdpMachines()
        reduce { state.copy(addRdpMachineSheetVisible = false) }
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, machine.name)))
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
        val machines =
            sessionRepository
                .getProfiles()
                .mapNotNull { it.toVncMachine() }
                .sortedBy { it.name.lowercase() }
        host.intent { reduce { state.copy(vncMachines = machines) } }
    }

    suspend fun refreshRdpMachines() {
        val machines = rdpMachineStore.loadMachines()
        host.intent { reduce { state.copy(rdpMachines = machines) } }
    }
}
