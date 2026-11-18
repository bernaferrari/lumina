package com.lumina.ui.components.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.lumina.ui.components.LuminaAddRdpMachineSheet
import com.lumina.ui.components.LuminaAddVncMachineSheet
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.HomeViewModel

/** What finishing Add computer does: open the computer (Home) or keep it (Saved computers). */
internal enum class AddComputerOutcome { Open, Save }

/**
 * Where Add computer is: closed, on one of its pages, or on the VNC or Remote Desktop form it
 * leads to. Also which saved VNC or RDP connection is being edited, since those use the same forms.
 * Only plain values are kept, so it survives configuration changes and process death.
 */
@Stable
internal class AddComputerFlowState(
    open: Boolean = false,
    nearby: Boolean = false,
    services: Boolean = false,
    address: Boolean = false,
    initialAddress: String = "",
    initialName: String = "",
    vnc: Boolean = false,
    rdp: Boolean = false,
    gliff: Boolean = false,
    editingVncId: String? = null,
    editingRdpId: String? = null,
) {
    var open by mutableStateOf(open)
        private set
    var startWithNearby by mutableStateOf(nearby)
        private set
    var startWithServices by mutableStateOf(services)
        private set
    var startWithAddress by mutableStateOf(address)
        private set
    var initialAddress by mutableStateOf(initialAddress)
        private set
    var initialName by mutableStateOf(initialName)
        private set
    var vncOpen by mutableStateOf(vnc)
        private set
    var rdpOpen by mutableStateOf(rdp)
        private set
    var gliffOpen by mutableStateOf(gliff)
        private set
    var editingVncId by mutableStateOf(editingVncId)
    var editingRdpId by mutableStateOf(editingRdpId)

    /** Opens Add computer, optionally on one of its pages with an address already filled in. */
    fun show(
        nearby: Boolean = false,
        services: Boolean = false,
        address: Boolean = false,
        initialAddress: String = "",
        initialName: String = "",
    ) {
        startWithNearby = nearby
        startWithServices = services
        startWithAddress = address
        this.initialAddress = initialAddress
        this.initialName = initialName
        vncOpen = false
        rdpOpen = false
        gliffOpen = false
        open = true
    }

    fun close() {
        open = false
        startWithNearby = false
        startWithServices = false
        startWithAddress = false
        initialAddress = ""
        initialName = ""
    }

    fun openVnc() {
        close()
        vncOpen = true
    }

    fun openRdp() {
        close()
        rdpOpen = true
    }

    fun openGliff() {
        close()
        gliffOpen = true
    }

    fun closeServices() {
        vncOpen = false
        rdpOpen = false
        gliffOpen = false
        editingVncId = null
        editingRdpId = null
    }

    companion object {
        val Saver = listSaver<AddComputerFlowState, Any?>(
            save = {
                listOf(
                    it.open, it.startWithNearby, it.startWithServices, it.startWithAddress, it.initialAddress,
                    it.initialName, it.vncOpen, it.rdpOpen, it.editingVncId, it.editingRdpId, it.gliffOpen,
                )
            },
            restore = {
                AddComputerFlowState(
                    it[0] as Boolean, it[1] as Boolean, it[2] as Boolean, it[3] as Boolean, it[4] as String,
                    it[5] as String, it[6] as Boolean, it[7] as Boolean, it.getOrNull(10) as? Boolean ?: false,
                    it[8] as String?, it[9] as String?,
                )
            },
        )
    }
}

@Composable
internal fun rememberAddComputerFlowState(): AddComputerFlowState =
    rememberSaveable(saver = AddComputerFlowState.Saver) { AddComputerFlowState() }

/**
 * Add computer, the one way in on Home and on Saved computers: find nearby, an ID or address,
 * setting one up, VNC and Remote Desktop. [outcome] decides only how it ends — Home opens the
 * computer, Saved computers keeps it and stays on its list.
 *
 * The VNC and Remote Desktop forms (adding and editing) belong here too, so whichever screen
 * started them owns them: on iOS 26 Home stays composed under a pushed page, and a form kept in
 * the shared model would rise on both.
 */
@Composable
internal fun AddComputerFlow(flow: AddComputerFlowState, viewModel: HomeViewModel, outcome: AddComputerOutcome) {
    val state by viewModel.container.stateFlow.collectAsState()
    val save = outcome == AddComputerOutcome.Save
    val pairingRequestId = state.pairingRequestId.takeIf { state.pairingSaveOnly == save }
    val editingVnc = flow.editingVncId?.let { id -> state.vncMachines.firstOrNull { it.id == id } }
    val editingRdp = flow.editingRdpId?.let { id -> state.rdpMachines.firstOrNull { it.id == id } }

    // A one-time code that was accepted is opening a session: the sheet's work is done.
    LaunchedEffect(state.supportCodeLaunchRevision) {
        if (state.supportCodeLaunchRevision > 0) flow.close()
    }
    // Saving a pairing stays in the sheet until it lands, so a failure is shown where it happened.
    var savingPairing by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(savingPairing, state.pairingRequestId) {
        if (savingPairing == null || state.pairingRequestId == savingPairing) return@LaunchedEffect
        savingPairing = null
        if (state.pairingRequestId == null) flow.close()
    }

    LuminaAddVncMachineSheet(
        visible = flow.vncOpen || editingVnc != null,
        onDismiss = flow::closeServices,
        onSave = {
            viewModel.saveVncMachine(it)
            flow.closeServices()
        },
        existing = editingVnc,
        onBack = if (editingVnc == null) {
            {
                flow.closeServices()
                flow.show(services = true)
            }
        } else {
            null
        },
    )
    LuminaAddRdpMachineSheet(
        visible = flow.rdpOpen || editingRdp != null,
        onDismiss = flow::closeServices,
        onSave = { machine, password ->
            viewModel.saveRdpMachine(machine, password)
            flow.closeServices()
        },
        existing = editingRdp,
        onBack = if (editingRdp == null) {
            {
                flow.closeServices()
                flow.show(services = true)
            }
        } else {
            null
        },
    )

    if (flow.gliffOpen) {
        GliffSetupSheet(onDismiss = flow::closeServices, saveOnly = save) { gliff, password ->
            flow.closeServices()
            viewModel.saveGliffComputer(gliff, password, connect = !save)
        }
    }

    // Home also answers invitation links opened from elsewhere (state.pairingPreview without
    // the sheet open); a review Saved computers asked for is its own.
    val unsolicitedPreview = !save && pairingRequestId != null && state.pairingPreview != null
    if (!flow.open && !unsolicitedPreview) return
    fun leave() {
        viewModel.completeOnboarding()
        flow.close()
        viewModel.dismissPairing(pairingRequestId)
    }
    OmarchySetupSheet(
        startWithNearby = flow.startWithNearby,
        startWithServices = flow.startWithServices,
        startWithAddress = flow.startWithAddress,
        preview = state.pairingPreview.takeIf { pairingRequestId != null },
        initialAddress = flow.initialAddress,
        initialName = flow.initialName,
        error = state.pairingError?.takeIf { pairingRequestId != null }?.asString(),
        busy = pairingRequestId != null && state.pairingBusy,
        supportCodeBusy = state.supportCodeBusy,
        supportCodeError = state.supportCodeError?.asString(),
        relayEnabled = !state.relayUrl.isNullOrBlank(),
        nearbyHosts = state.nearbyHosts,
        discovering = state.isDiscovering,
        discoveryError = state.discoveryError?.asString(),
        saveOnly = save,
        onSelectHost = { hostId ->
            flow.close()
            if (save) viewModel.saveComputer(hostId) else viewModel.connectToHost(hostId)
        },
        onDiscover = { viewModel.discoverHosts(localOnly = true) },
        onAddress = { address ->
            flow.close()
            if (save) viewModel.saveAddress(address) else viewModel.connectToAddress(address)
        },
        onCode = { id, password ->
            flow.close()
            if (save) viewModel.saveRelayDevice(id, password) else viewModel.connectToRelayDevice(id, password)
        },
        onSupportCode = { code -> viewModel.connectToRelayWithSupportCode(code) },
        onPreview = { viewModel.previewPairing(it, saveOnly = save) },
        onConfirm = {
            if (save) {
                savingPairing = pairingRequestId
            } else {
                flow.close()
            }
            pairingRequestId?.let(viewModel::confirmPairing)
        },
        onDismiss = {
            savingPairing = null
            leave()
            viewModel.clearSupportCodeFeedback()
        },
        onVnc = {
            leave()
            flow.openVnc()
        },
        onRdp = {
            leave()
            flow.openRdp()
        },
        onGliff = {
            leave()
            flow.openGliff()
        },
    )
}
