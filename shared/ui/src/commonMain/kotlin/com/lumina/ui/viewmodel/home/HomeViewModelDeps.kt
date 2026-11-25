package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.usecase.GenerateInvitationUseCase
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.relay.RelayDevicePresence
import org.koin.core.annotation.Factory

/** Host discovery and saved-computer/machine repositories used by [com.lumina.ui.viewmodel.HomeViewModel]. */
@Factory
data class HomeDiscoveryDeps(
    val connectivity: ConnectivityManager,
    val hostRepository: HostRepository,
    val savedHostRepository: SavedHostRepository,
    val sessionRepository: SessionRepository,
    val rdpMachineStore: RdpMachineStore,
)

/** Relay registration, bootstrap, invitations, and pairing collaborators used by [com.lumina.ui.viewmodel.HomeViewModel]. */
@Factory
data class HomeRelayDeps(
    val relayDeviceRegistry: RelayDeviceRegistry,
    val relayBootstrapClient: RelayBootstrapClient,
    val relayPresence: RelayDevicePresence,
    val generateInvitation: GenerateInvitationUseCase,
    val pairingImport: PairingImportCoordinator,
)

/** Config, settings persistence, and interaction logging collaborators used by [com.lumina.ui.viewmodel.HomeViewModel]. */
@Factory
data class HomeSettingsDeps(
    val configRepository: ConfigRepository,
    val homeSettings: HomeSettingsCoordinator,
    val interactionLogger: InteractionLogger,
)
