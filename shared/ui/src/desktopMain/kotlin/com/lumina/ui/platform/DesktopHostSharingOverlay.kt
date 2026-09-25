package com.lumina.ui.platform

import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.tailscale.TailscaleStatus
import com.lumina.connectivity.tailscale.TailscaleSetupState
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun DesktopHostSharingOverlay() {
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val tailscaleProbe: TailscaleProbe = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    val visible by DesktopHostSharingUi.showOnboarding.collectAsState()
    val sharingPort by DesktopHostLauncher.port.collectAsState()
    val running by DesktopHostLauncher.isRunning.collectAsState()
    val nearbyReady by DesktopHostLauncher.nearbyReady.collectAsState()
    val nearbyEnabled by DesktopHostLauncher.nearbyEnabled.collectAsState()
    val hostStatus by DesktopHostLauncher.statusMessage.collectAsState()
    val fingerprint by DesktopHostLauncher.fingerprint.collectAsState()
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    if (!visible) return

    var showPairing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var tailscale by remember { mutableStateOf<TailscaleStatus?>(null) }
    var tailscaleCheckFailed by remember { mutableStateOf(false) }
    val connectivity = appConfig.connectivity
    LaunchedEffect(Unit) {
        while (true) {
            try {
                tailscale = tailscaleProbe.status()
                tailscaleCheckFailed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                tailscaleCheckFailed = true
            }
            delay(10_000)
        }
    }
    if (showPairing) {
        DesktopPairingDialog(tailscale?.localIp?.takeIf { tailscale?.available == true }, sharingPort, onDismiss = { showPairing = false })
        return
    }
    DesktopSharingPanel(
        running = running,
        nearbyEnabled = nearbyEnabled,
        nearbyStatus = when {
            !nearbyEnabled -> "Hidden from nearby devices"
            !running -> "Visible when sharing starts"
            nearbyReady -> "Discoverable on your network"
            else -> "Nearby discovery unavailable"
        },
        tailscaleStatus = when {
            tailscaleCheckFailed -> "Couldn’t check Tailscale"
            tailscale == null -> "Checking…"
            tailscale?.setupState == TailscaleSetupState.CONNECTED -> if (running) tailscale?.localIp ?: "Connected" else "Connected"
            tailscale?.setupState == TailscaleSetupState.SIGN_IN_REQUIRED -> "Sign in to Tailscale"
            tailscale?.setupState == TailscaleSetupState.STOPPED -> "Tailscale is stopped"
            tailscale?.setupState == TailscaleSetupState.NOT_INSTALLED -> "Not installed"
            else -> "Couldn’t check Tailscale"
        },
        tailscaleAddress = tailscale?.localIp?.takeIf { tailscale?.available == true },
        connectionCode = connectivity.relayDeviceId?.takeIf { !connectivity.relayUrl.isNullOrBlank() && it.isNotBlank() },
        relayStatus = if (connectivity.relayUrl.isNullOrBlank()) null else when {
            homeState.isRegisteringRelayDevice -> "Setting up…"
            connectivity.relayDeviceId.isNullOrBlank() -> "Set up when sharing starts"
            running -> "Configured"
            else -> "Available when sharing starts"
        },
        busy = busy,
        error = error ?: hostStatus,
        permissionNote = hostOnboardingPermissionStep()?.body,
        accessNote = "Being visible doesn’t grant access. Pair a device to let it connect.",
        continuesInBackground = DesktopHostLauncher.continuesInBackground,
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
                        homeViewModel.ensureHostReady().getOrThrow()
                        DesktopHostLauncher.startFromSettings(appConfig.streaming)
                        showPairing = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "Couldn’t start sharing."
                    } finally {
                        busy = false
                    }
                }
            }
        },
        onSetupTailscale = if (tailscale?.setupState in setOf(
            TailscaleSetupState.NOT_INSTALLED, TailscaleSetupState.SIGN_IN_REQUIRED, TailscaleSetupState.STOPPED,
        )) {
            {
                runCatching { uriHandler.openUri("https://tailscale.com/kb/1017/install") }
                    .onFailure { error = "Couldn’t open the setup guide. Visit tailscale.com/download." }
            }
        } else null,
        onDismiss = DesktopHostSharingUi::closeOnboarding,
        onNearbyChange = { enabled ->
            scope.launch {
                busy = true
                error = null
                try {
                    DesktopHostLauncher.setNearbyEnabled(enabled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "Couldn’t change nearby visibility."
                } finally {
                    busy = false
                }
            }
        },
        onCopyAddress = { tailscale?.localIp?.let(::writeClipboardText) },
        onCopyCode = {
            writeClipboardText(buildString {
                append("Device ID: ").append(connectivity.relayDeviceId.orEmpty())
                connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }?.let { append("\nPassword: ").append(it) }
            })
        },
        onStartStop = {
            scope.launch {
                busy = true
                error = null
                try {
                    if (running) {
                        DesktopHostLauncher.stopSharing()
                    } else {
                        homeViewModel.ensureHostReady().getOrThrow()
                        DesktopHostLauncher.startFromSettings(appConfig.streaming)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "Couldn’t start sharing."
                } finally {
                    busy = false
                }
            }
        },
    )
}
