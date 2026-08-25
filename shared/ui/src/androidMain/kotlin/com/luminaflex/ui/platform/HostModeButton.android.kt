package com.luminaflex.ui.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.host.AndroidHostService
import com.luminaflex.engine.host.HostSessionManager
import com.luminaflex.engine.host.isRemoteControlAccessibilityEnabled
import com.luminaflex.engine.host.openAccessibilitySettings
import com.luminaflex.ui.res.*
import com.luminaflex.ui.security.SetPinDialog
import com.luminaflex.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.java.KoinJavaComponent.getKoin

@Composable
actual fun HostModeButton(modifier: Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configRepository: ConfigRepository = koinInject()
    val homeViewModel: HomeViewModel = koinInject()
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    var relayUrlDraft by remember(appConfig.connectivity.relayUrl) {
        mutableStateOf(appConfig.connectivity.relayUrl.orEmpty())
    }
    var showHostPinDialog by remember { mutableStateOf(false) }
    val profile = StreamQualityProfiles.resolve(appConfig.streaming)
    val hostManager = remember { getKoin().get<HostSessionManager>() }
    val running by hostManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var liveNotification by remember { mutableStateOf(true) }
    var showOnboarding by remember { mutableStateOf(false) }
    var pendingStartAfterOnboarding by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        liveNotification = configRepository.getConfig().app.hostLiveNotification
    }

    val screenCaptureLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                scope.launch {
                    startAndroidHost(context, result.resultCode, result.data!!, liveNotification, configRepository)
                }
            }
        }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) {
            launchScreenCapture(context, screenCaptureLauncher)
        }

    fun beginScreenCapture() {
        scope.launch {
            val notificationEnabled = configRepository.getConfig().app.hostLiveNotification
            liveNotification = notificationEnabled
            if (notificationEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } else {
                launchScreenCapture(context, screenCaptureLauncher)
            }
        }
    }

    var remoteControlEnabled by remember { mutableStateOf(isRemoteControlAccessibilityEnabled(context)) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, showOnboarding) {
        val observer = LifecycleEventObserver { _, event ->
            if (showOnboarding && event == Lifecycle.Event.ON_RESUME) {
                remoteControlEnabled = isRemoteControlAccessibilityEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (showOnboarding) remoteControlEnabled = isRemoteControlAccessibilityEnabled(context)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    SetPinDialog(
        visible = showHostPinDialog,
        onDismiss = { showHostPinDialog = false },
        onConfirm = { pin ->
            homeViewModel.setAppPin(pin)
            showHostPinDialog = false
        },
    )

    HostOnboardingSheet(
        visible = showOnboarding,
        onDismiss = {
            showOnboarding = false
            pendingStartAfterOnboarding = false
        },
        onPrepareSharing = {
            scope.launch { homeViewModel.ensureHostReady() }
        },
        onStartSharing = {
            Result.success(Unit)
        },
        onSharingStarted = {
            pendingStartAfterOnboarding = true
            showOnboarding = false
        },
        relayUrl = appConfig.connectivity.relayUrl,
        relayDeviceId = appConfig.connectivity.relayDeviceId,
        relayDevicePassword = appConfig.connectivity.relayDevicePassword,
        isRegisteringRelay = homeState.isRegisteringRelayDevice,
        relayUrlDraft = relayUrlDraft,
        onRelayUrlDraftChange = { relayUrlDraft = it },
        onApplyRelayUrl = { url -> homeViewModel.configureRelayForHost(url) },
        requirePinSet = true,
        hasPinSet = appConfig.security.pinHash != null,
        onSetPinRequested = { showHostPinDialog = true },
        remoteControlHint =
        if (remoteControlEnabled) {
            "Accessibility control is enabled — viewers can tap and scroll on this device."
        } else {
            "Enable LuminaFlex Remote Control in Accessibility so viewers can control this phone while you host."
        },
        onOpenRemoteControlSettings = { openAccessibilitySettings(context) },
        remoteControlPermissionSatisfied = remoteControlEnabled,
    )

    LaunchedEffect(pendingStartAfterOnboarding, showOnboarding) {
        if (pendingStartAfterOnboarding && !showOnboarding) {
            pendingStartAfterOnboarding = false
            beginScreenCapture()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Quality: ${profile.label} (${profile.detailLine})",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (running.running) {
            FilledTonalButton(
                onClick = {
                    context.startService(AndroidHostService.stopIntent(context))
                },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = stringResource(Res.string.host_stop_sharing))
                Text(stringResource(Res.string.host_stop_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        } else {
            Button(
                onClick = { showOnboarding = true },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ScreenShare, contentDescription = stringResource(Res.string.host_start_sharing))
                Text(stringResource(Res.string.host_start_sharing), modifier = Modifier.padding(start = 8.dp))
            }
        }
        Text(
            text = hostOnboardingFooterHint(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun launchScreenCapture(context: Context, launcher: ActivityResultLauncher<Intent>) {
    val manager = context.getSystemService(MediaProjectionManager::class.java)
    launcher.launch(manager.createScreenCaptureIntent())
}

private suspend fun startAndroidHost(
    context: Context,
    resultCode: Int,
    resultData: Intent,
    liveNotification: Boolean,
    configRepository: ConfigRepository,
) {
    val config = configRepository.getConfig()
    val profile = StreamQualityProfiles.resolve(config.streaming)
    val connectivity = config.connectivity
    val intent =
        AndroidHostService.startIntent(
            context = context,
            resultCode = resultCode,
            resultData = resultData,
            fps = profile.targetFps,
            maxWidth = profile.resolution.width,
            maxHeight = profile.resolution.height,
            bitrateKbps = profile.targetBitrateKbps,
            liveNotification = liveNotification,
            mdnsAdvertise = connectivity.mdnsDiscovery,
            advertiseHostId = connectivity.relayDeviceId?.takeIf { it.isNotBlank() } ?: "lumina-android",
            advertiseHostName = connectivity.relayDeviceName?.takeIf { it.isNotBlank() } ?: "Android device",
            e2eeCredential =
            config.viewer.relayConnectPassword?.takeIf { it.isNotBlank() }
                ?: connectivity.relayDevicePassword?.takeIf { it.isNotBlank() },
        )
    context.startForegroundService(intent)
}
