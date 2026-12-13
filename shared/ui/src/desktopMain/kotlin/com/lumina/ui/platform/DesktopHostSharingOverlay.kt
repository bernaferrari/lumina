package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.tailscale.TailscaleSetupState
import com.lumina.connectivity.tailscale.TailscaleStatus
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_lumina_id_npassword
import com.lumina.ui.res.pio_lumina_id_code
import com.lumina.ui.res.platform_couldn_t_change_nearby_visibility
import com.lumina.ui.res.platform_couldn_t_open_the_setup_guide
import com.lumina.ui.res.platform_couldn_t_start_sharing
import com.lumina.ui.res.platform_direct_sharing_only
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
fun DesktopHostSharingOverlay() {
    val l10nCouldnTStartSharing = stringResource(Res.string.platform_couldn_t_start_sharing)
    val l10nCouldnTOpenThe = stringResource(Res.string.platform_couldn_t_open_the_setup_guide)
    val l10nCouldnTChangeNearby = stringResource(Res.string.platform_couldn_t_change_nearby_visibility)
    val l10nLuminaIdCode = stringResource(Res.string.pio_lumina_id_code)
    val l10nLuminaIdPasswordCode = stringResource(Res.string.common_lumina_id_npassword)
    val visible by DesktopHostSharingUi.showOnboarding.collectAsState()
    if (!visible) return
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    androidx.compose.runtime.DisposableEffect(homeViewModel) { onDispose { homeViewModel.close() } }
    val tailscaleProbe: TailscaleProbe = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.collectConfigAsState()
    val sharingPort by DesktopHostLauncher.current.port.collectAsState()
    val running by DesktopHostLauncher.current.isRunning.collectAsState()
    val nearbyReady by DesktopHostLauncher.current.nearbyReady.collectAsState()
    val nearbyEnabled by DesktopHostLauncher.current.nearbyEnabled.collectAsState()
    val hostStatus by DesktopHostLauncher.current.statusMessage.collectAsState()
    val fingerprint by DesktopHostLauncher.current.fingerprint.collectAsState()
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    var showPairing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember(running) { mutableStateOf<String?>(null) }
    var tailscale by remember { mutableStateOf<TailscaleStatus?>(null) }
    var tailscaleCheckFailed by remember { mutableStateOf(false) }
    val connectivity = appConfig.connectivity
    var directOnly by remember { mutableStateOf(false) }
    suspend fun startSharing() {
        val registered = homeViewModel.ensureHostReady()
        if (!connectivity.directP2P) registered.getOrThrow()
        DesktopHostLauncher.current.startFromSettings(appConfig.streaming)
        directOnly = registered.isFailure
    }

    LaunchedEffect(Unit) {
        while (true) {
            try {
                tailscale = tailscaleProbe.status()
                tailscaleCheckFailed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                tailscale = null
                tailscaleCheckFailed = true
            }
            delay(10_000)
        }
    }
    LaunchedEffect(running) {
        if (!running) showPairing = false
    }
    if (showPairing && running) {
        DesktopPairingDialog(
            tailscaleAddress = tailscale?.localIp?.takeIf { tailscale?.available == true },
            port = sharingPort,
            checkingTailscale = tailscale == null && !tailscaleCheckFailed,
            onDismiss = { showPairing = false },
        )
        return
    }
    DesktopSharingPanel(
        running = running,
        nearbyEnabled = nearbyEnabled,
        nearbyReady = nearbyReady,
        tailscaleAddress = tailscale?.localIp?.takeIf { tailscale?.available == true },
        tailscaleConnected = tailscale?.setupState == TailscaleSetupState.CONNECTED,
        connectionCode = DesktopHostLauncher.current.sharingRelayId(connectivity),
        connectionPassword = connectivity.relayDevicePassword?.takeIf { it.isNotBlank() },
        busy = busy,
        error = error ?: hostStatus ?: if (running && directOnly) stringResource(Res.string.platform_direct_sharing_only) else null,
        fingerprint = fingerprint,
        onPairDevice = {
            if (running) {
                showPairing = true
            } else {
                // Pairing needs a running host; start it for the person instead of disabling the row.
                scope.launch {
                    busy = true
                    error = null
                    try {
                        startSharing()
                        showPairing = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: l10nCouldnTStartSharing
                    } finally {
                        busy = false
                    }
                }
            }
        },
        onSetupTailscale = if (tailscale?.setupState in setOf(
                TailscaleSetupState.NOT_INSTALLED,
                TailscaleSetupState.SIGN_IN_REQUIRED,
                TailscaleSetupState.STOPPED,
            )
        ) {
            {
                runCatching { uriHandler.openUri("https://tailscale.com/kb/1017/install") }
                    .onFailure { error = l10nCouldnTOpenThe }
            }
        } else {
            null
        },
        onDismiss = DesktopHostSharingUi::closeOnboarding,
        onNearbyChange = { enabled ->
            scope.launch {
                busy = true
                error = null
                try {
                    DesktopHostLauncher.current.setNearbyEnabled(enabled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: l10nCouldnTChangeNearby
                } finally {
                    busy = false
                }
            }
        },
        onCopyAddress = { tailscale?.localIp?.let(::writeClipboardText) },
        onCopyCode = {
            val id = connectivity.relayDeviceId.orEmpty()
            writeClipboardText(
                connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }?.let { l10nLuminaIdPasswordCode.fill(id, it) }
                    ?: l10nLuminaIdCode.fill(id),
            )
        },
        onStartStop = {
            scope.launch {
                busy = true
                error = null
                try {
                    if (running) {
                        DesktopHostLauncher.current.stopSharing()
                    } else {
                        startSharing()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: l10nCouldnTStartSharing
                } finally {
                    busy = false
                }
            }
        },
    )
}
