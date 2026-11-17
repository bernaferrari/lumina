package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectionMode
import com.lumina.connectivity.pairing.PairingPreview
import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.CodecPreference
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.FrameRateCap
import com.lumina.domain.model.HostPowerAction
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.ResolutionCap
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.SessionInvitation
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.model.VncMachine
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_add_a_connection_server_to_reach
import com.lumina.ui.res.msg_android_phone
import com.lumina.ui.res.msg_connected_to_the_server_as_share
import com.lumina.ui.res.msg_find_your_computers_and_phones_on
import com.lumina.ui.res.msg_iphone
import com.lumina.ui.res.msg_linux_pc
import com.lumina.ui.res.msg_mac
import com.lumina.ui.res.msg_on_this_network
import com.lumina.ui.res.msg_on_your_tailnet
import com.lumina.ui.res.msg_over_tailscale
import com.lumina.ui.res.msg_over_the_internet
import com.lumina.ui.res.msg_over_your_private_network
import com.lumina.ui.res.msg_ready_your_id_is_share_it
import com.lumina.ui.res.msg_smart_1080p
import com.lumina.ui.res.msg_start_sharing_this_device_to_get
import com.lumina.ui.res.msg_tailscale_device
import com.lumina.ui.res.msg_web
import com.lumina.ui.res.msg_windows_pc
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim

/**
 * Immutable settings projected into the home surface. Every field is derived from
 * [LuminaConfig] by [toHomeSettingsState] — including the computed summary strings —
 * so there is no hand-synced mirror to keep aligned: setters persist config and the
 * projection is re-derived from the updated config.
 */
data class HomeSettingsState(
    val autoFindDevices: Boolean = true,
    val autoConnectEnabled: Boolean = false,
    val lastConnectedHostName: String? = null,
    val tailscaleEnabled: Boolean = false,
    val phoneViewportDefault: Boolean = false,
    val hostLiveNotification: Boolean = true,
    val theme: String = "system",
    val accent: String = "dynamic",
    val matchHostTheme: Boolean = true,
    val reduceMotion: Boolean = false,
    val streamQualityPreset: StreamQualityPreset = StreamQualityPreset.AUTO,
    val highQualityColor: Boolean = false,
    val smoothScaling: Boolean = true,
    /** The other computer's sound plays here, and this one's goes along when it's shared. */
    val computerSound: Boolean = true,
    val streamQualitySummary: UiText = uiText(Res.string.msg_smart_1080p),
    val frameRateLock: Boolean = true,
    val targetFps: Int = 60,
    val requirePin: Boolean = false,
    val hasPinSet: Boolean = false,
    val biometricUnlock: Boolean = true,
    val auditLogging: Boolean = false,
    val developerMode: Boolean = false,
    val hotCorners: Boolean = true,
    val onDisconnectAction: HostPowerAction = HostPowerAction.NONE,
    val trustedHosts: List<String> = emptyList(),
    val lastConnectedHostId: String? = null,
    /** When each computer last connected (epoch ms). */
    val lastConnectedAt: Map<String, Long> = emptyMap(),
    val menuBarIconEnabled: Boolean = true,
    val hideDockWhenBackgrounded: Boolean = false,
    val turnUrl: String = "",
    val turnUsername: String = "",
    val turnCredential: String = "",
    val collaboration: Boolean = false,
    val aiAssist: Boolean = false,
    val printing: Boolean = false,
    val relayUrl: String = "",
    val relayEnrollmentToken: String = "",
    val relayOnboardingHint: UiText = verbatim(""),
    val autoReconnectSessions: Boolean = true,
    val transportPreference: TransportPreference = TransportPreference.AUTO,
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    val resolutionCap: ResolutionCap = ResolutionCap.NATIVE,
    val frameRateCap: FrameRateCap = FrameRateCap.FPS_60,
    val allowCidrList: String = "",
    val maxSessionMinutes: Int = 0,
    val idleTimeoutMinutes: Int = 0,
    val onboardingCompleted: Boolean = false,
)

/** Complete state rendered by the home and settings surfaces. */
data class HomeState(
    val hosts: List<RemoteHost> = emptyList(),
    val savedHosts: List<RemoteHost> = emptyList(),
    val nearbyHosts: List<RemoteHost> = emptyList(),
    val addressBook: List<SavedHost> = emptyList(),
    val transportOverrides: Map<String, TransportPreference> = emptyMap(),
    val isDiscovering: Boolean = false,
    /** Saved computers have been read from storage; until then, an empty list means "not yet". */
    val hostsLoaded: Boolean = false,
    /** Saved VNC and RDP computers have been read, as for [hostsLoaded]. */
    val machinesLoaded: Boolean = false,
    val vncReadFailed: Boolean = false,
    val rdpReadFailed: Boolean = false,
    val discoveryError: UiText? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectionMode: ConnectionMode = ConnectionMode.IDLE,
    val tailscaleActive: Boolean = false,
    /** Why this device couldn't register with the connection server, shown in Settings. */
    val relayError: UiText? = null,
    val settingsVisible: Boolean = false,
    val settings: HomeSettingsState = HomeSettingsState(),
    val statusMessage: UiText = uiText(Res.string.msg_find_your_computers_and_phones_on),
    val isAutoConnecting: Boolean = false,
    val relayUrl: String? = null,
    val relayDeviceId: String? = null,
    val relayDevicePassword: String? = null,
    val relayDeviceName: String? = null,
    val isRegisteringRelayDevice: Boolean = false,
    val pendingInvitation: SessionInvitation? = null,
    val invitationDialogVisible: Boolean = false,
    val invitationUrl: String? = null,
    val invitationWebUrl: String? = null,
    val isGeneratingInvitation: Boolean = false,
    val vncMachines: List<VncMachine> = emptyList(),
    val rdpMachines: List<RdpMachine> = emptyList(),
    val configHydrated: Boolean = false,
    val pairingPreview: PairingPreview? = null,
    val pairingError: UiText? = null,
    val pairingBusy: Boolean = false,
    /** The pending [pairingPreview] came from Saved computers' Add: confirming saves, never connects. */
    val pairingSaveOnly: Boolean = false,
    val supportCodeBusy: Boolean = false,
    val supportCodeError: UiText? = null,
    /** Advances only after the one-time code was accepted and a session launch was requested. */
    val supportCodeLaunchRevision: Long = 0,
)

sealed interface HomeSideEffect {
    data class NavigateToSession(val hostId: String, val companionMode: Boolean = false) : HomeSideEffect

    data class ShowMessage(val message: UiText) : HomeSideEffect

    data class CopyConfigYaml(val yaml: String) : HomeSideEffect
}

internal fun LuminaConfig.toHomeSettingsState(): HomeSettingsState {
    val visibleQualityPreset =
        if (streaming.qualityPreset == StreamQualityPreset.WIDE_P3) {
            StreamQualityPreset.SHARP_4K
        } else {
            streaming.qualityPreset
        }
    val profile =
        StreamQualityProfiles.resolve(
            streaming.copy(
                qualityPreset = visibleQualityPreset,
                wideColorEnabled = streaming.wideColorEnabled || streaming.qualityPreset == StreamQualityPreset.WIDE_P3,
            ),
        )
    return HomeSettingsState(
        autoFindDevices = connectivity.mdnsDiscovery,
        autoConnectEnabled = app.autoConnectEnabled,
        lastConnectedHostName = viewer.lastConnectedHostName,
        tailscaleEnabled = connectivity.tailscaleEnabled,
        phoneViewportDefault = viewer.lastViewportPresetId != ViewportPreset.Full.id,
        hostLiveNotification = app.hostLiveNotification,
        theme = app.theme,
        accent = app.accent,
        matchHostTheme = app.matchHostTheme,
        reduceMotion = app.reduceMotion,
        streamQualityPreset = visibleQualityPreset,
        highQualityColor = streaming.wideColorEnabled || streaming.qualityPreset == StreamQualityPreset.WIDE_P3,
        smoothScaling = viewer.smoothScaling,
        computerSound = features.sessionAudio,
        streamQualitySummary = qualityProfileSummary(profile),
        frameRateLock = streaming.frameRateLock,
        targetFps = streaming.targetFps,
        requirePin = security.requirePin,
        hasPinSet = !security.pinHash.isNullOrBlank(),
        biometricUnlock = security.biometricUnlock,
        auditLogging = security.auditLogging,
        developerMode = features.developerMode,
        hotCorners = features.hotCorners,
        onDisconnectAction = security.onDisconnectAction,
        trustedHosts = security.trustedHosts,
        lastConnectedHostId = viewer.lastConnectedHostId,
        lastConnectedAt = viewer.lastConnectedAt,
        menuBarIconEnabled = app.menuBarIconEnabled,
        hideDockWhenBackgrounded = app.hideDockWhenBackgrounded,
        turnUrl = connectivity.turnUrl.orEmpty(),
        turnUsername = connectivity.turnUsername.orEmpty(),
        turnCredential = connectivity.turnCredential.orEmpty(),
        collaboration = features.collaboration,
        aiAssist = features.aiAssist,
        printing = features.printing,
        relayUrl = connectivity.relayUrl.orEmpty(),
        relayEnrollmentToken = connectivity.relayEnrollmentToken.orEmpty(),
        relayOnboardingHint = relayOnboardingHintLine(this),
        autoReconnectSessions = app.autoReconnectSessions,
        transportPreference = app.transportPreference,
        codecPreference = streaming.codecPreference,
        resolutionCap = streaming.resolutionCap,
        frameRateCap = streaming.frameRateCap,
        allowCidrList = security.allowCidrList.joinToString(", "),
        maxSessionMinutes = security.maxSessionMinutes,
        idleTimeoutMinutes = security.idleTimeoutMinutes,
        onboardingCompleted = app.onboardingCompleted,
    )
}

private fun relayOnboardingHintLine(config: LuminaConfig): UiText {
    val relayUrl = config.connectivity.relayUrl?.trim().orEmpty()
    val deviceId = config.connectivity.relayDeviceId?.trim().orEmpty()
    val hasPassword =
        !config.connectivity.relayDevicePassword.isNullOrBlank() ||
            !config.viewer.relayConnectPassword.isNullOrBlank()
    return when {
        relayUrl.isEmpty() -> uiText(Res.string.msg_add_a_connection_server_to_reach)
        deviceId.isEmpty() -> uiText(Res.string.msg_start_sharing_this_device_to_get)
        hasPassword -> uiText(Res.string.msg_ready_your_id_is_share_it, deviceId)
        else -> uiText(Res.string.msg_connected_to_the_server_as_share, deviceId)
    }
}

/**
 * A tailnet peer listing is network presence, not a verified Lumina endpoint: the row
 * shows where the device was seen and never implies a route until an authenticated
 * result (or an explicit address) proves one.
 */
fun isTailnetCandidate(host: RemoteHost): Boolean = host.path == ConnectivityPath.TAILSCALE &&
    host.presence.discoverySighting == DiscoverySighting.TAILNET_PEER &&
    host.presence.authenticatedReachability != AuthenticatedReachability.REACHABLE

/** Tailscale's peer listing has no operating-system metadata; never turn its placeholder into a device claim. */
fun isUnverifiedTailnetDevice(host: RemoteHost): Boolean = host.path == ConnectivityPath.TAILSCALE &&
    host.presence.lastVerifiedEpochMs == null &&
    (host.presence.discoverySighting == DiscoverySighting.TAILNET_PEER || host.presence.discoverySighting == DiscoverySighting.NOT_SIGHTED)

/** How a session reaches its computer, in words people use; null when there's nothing worth saying. */
fun connectivityPathLabel(path: ConnectivityPath): UiText? = when (path) {
    ConnectivityPath.TAILSCALE -> uiText(Res.string.msg_over_tailscale)
    ConnectivityPath.MDNS -> uiText(Res.string.msg_on_this_network)
    ConnectivityPath.RELAY -> uiText(Res.string.msg_over_the_internet)
    ConnectivityPath.WIREGUARD -> uiText(Res.string.msg_over_your_private_network)
    ConnectivityPath.PRECONNECT, ConnectivityPath.MANUAL, ConnectivityPath.DIRECT_P2P -> null
}

/** Row label for [host]: tailnet candidates say where the device is, not how a session reaches it. */
fun connectivityPathLabel(host: RemoteHost): UiText? =
    if (isTailnetCandidate(host)) uiText(Res.string.msg_on_your_tailnet) else connectivityPathLabel(host.path)

fun friendlyPlatformLabel(platform: Platform): UiText = when (platform) {
    Platform.MACOS -> uiText(Res.string.msg_mac)
    Platform.WINDOWS -> uiText(Res.string.msg_windows_pc)
    Platform.LINUX -> uiText(Res.string.msg_linux_pc)
    Platform.ANDROID -> uiText(Res.string.msg_android_phone)
    Platform.IOS -> uiText(Res.string.msg_iphone)
    Platform.WEB -> uiText(Res.string.msg_web)
}

fun friendlyPlatformLabel(host: RemoteHost): UiText =
    if (isUnverifiedTailnetDevice(host)) uiText(Res.string.msg_tailscale_device) else friendlyPlatformLabel(host.platform)

/**
 * Lumina computers for the home list, in the user's own order: [HomeState.hosts] then
 * [HomeState.savedHosts] (already ordered by last seen), never re-sorted here —
 * availability is a row's status, not its position. A VNC or RDP computer is saved as a
 * machine and also as a host record; it's shown once, as its machine row.
 */
internal fun homeComputers(state: HomeState): List<RemoteHost> {
    val machineIds = state.vncMachines.map { it.hostEndpointId() }.toSet() + state.rdpMachines.map { it.hostEndpointId() }
    val all = (state.hosts + state.savedHosts).distinctBy { it.id }.filterNot { it.id in machineIds }
    val capableLuminaAddresses = all.asSequence()
        .filterNot { it.id.startsWith("sunshine://") }
        .filter(::luminaShadowsSunshineTwin)
        .mapNotNull { it.address?.lowercase() }
        .toSet()
    return collapseSameComputer(
        all.filterNot {
            it.id.startsWith("sunshine://") &&
                (it.address ?: it.id.removePrefix("sunshine://")).lowercase() in capableLuminaAddresses
        },
    )
}

/**
 * One row per computer. Re-pairing, a new address or a Sunshine route leaves older records
 * of the same computer behind (same name, same kind of computer). When one of them can be
 * reached now, the others are just stale and step aside; when none can, the most recently
 * used one stands for the computer. Two computers that are both reachable always both show.
 */
internal fun collapseSameComputer(hosts: List<RemoteHost>): List<RemoteHost> {
    fun available(host: RemoteHost) = host.online ||
        host.presence.discoverySighting == DiscoverySighting.MDNS ||
        host.presence.authenticatedReachability == AuthenticatedReachability.REACHABLE
    val keep = hosts
        .groupBy { it.displayName.trim().lowercase() to it.platform }
        .values
        .flatMap { group ->
            if (group.size == 1) return@flatMap group
            val reachable = group.filter(::available)
            reachable.ifEmpty { listOf(group.maxBy { it.lastSeen.orEmpty() }) }
        }
        .map { it.id }
        .toSet()
    return hosts.filter { it.id in keep }
}

/**
 * A Lumina record hides its sunshine:// twin only when it is at least as capable: proven
 * working on that address, via [RemoteHost.online] or an authenticated REACHABLE presence.
 * Discovery alone never qualifies — an unproven Lumina entry might not accept the
 * connection the Sunshine entry would, so both stay and each shows its own status.
 */
internal fun luminaShadowsSunshineTwin(lumina: RemoteHost): Boolean =
    lumina.online || lumina.presence.authenticatedReachability == AuthenticatedReachability.REACHABLE
