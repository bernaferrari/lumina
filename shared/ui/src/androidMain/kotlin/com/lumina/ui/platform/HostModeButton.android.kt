package com.lumina.ui.platform

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.host.AndroidHostService
import com.lumina.engine.host.HostAudioSharing
import com.lumina.engine.host.HostSessionManager
import com.lumina.engine.host.isRemoteControlAccessibilityEnabled
import com.lumina.engine.host.openAccessibilitySettings
import com.lumina.engine.platform.thisDeviceName
import com.lumina.ui.config.collectConfigAsState
import com.lumina.ui.res.*
import com.lumina.ui.security.SetPinDialog
import com.lumina.ui.viewmodel.HomeViewModel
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
    androidx.compose.runtime.DisposableEffect(homeViewModel) { onDispose { homeViewModel.close() } }
    val homeState by homeViewModel.container.stateFlow.collectAsState()
    val appConfig by configRepository.collectConfigAsState()
    var relayUrlDraft by remember(appConfig.connectivity.relayUrl) {
        mutableStateOf(appConfig.connectivity.relayUrl.orEmpty())
    }
    var showHostPinDialog by remember { mutableStateOf(false) }
    val hostManager = remember { getKoin().get<HostSessionManager>() }
    val running by hostManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var liveNotification by remember { mutableStateOf(true) }
    var shareAudio by rememberSaveable { mutableStateOf(false) }
    var viewOnly by rememberSaveable { mutableStateOf(false) }
    var pendingControl by rememberSaveable { mutableStateOf(false) }
    var showOnboarding by remember { mutableStateOf(false) }
    var pendingStartAfterOnboarding by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        liveNotification = configRepository.getConfig().app.hostLiveNotification
    }

    val screenCaptureLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val token = result.data
            if (result.resultCode == Activity.RESULT_OK && token != null) {
                scope.launch {
                    startAndroidHost(
                        context,
                        result.resultCode,
                        token,
                        liveNotification,
                        shareAudio,
                        pendingControl,
                        configRepository,
                    )
                }
            }
        }

    fun launchProjection() {
        pendingControl = !viewOnly && isRemoteControlAccessibilityEnabled(context)
        launchScreenCapture(context, screenCaptureLauncher, allowControl = pendingControl)
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) {
            launchProjection()
        }

    fun requestNotificationAndCapture() {
        if (liveNotification &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchProjection()
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestNotificationAndCapture()
    }

    fun beginScreenCapture() {
        scope.launch {
            liveNotification = configRepository.getConfig().app.hostLiveNotification
            if (shareAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                requestNotificationAndCapture()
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
            stringResource(Res.string.pio_accessibility_control_enabled)
        } else {
            stringResource(Res.string.pio_enable_lumina_remote_control)
        },
        onOpenRemoteControlSettings = { openAccessibilitySettings(context) },
        remoteControlPermissionSatisfied = remoteControlEnabled || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        readyOptions = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                SharingOption(
                    label = stringResource(Res.string.host_share_app_view_only),
                    selected = viewOnly || !remoteControlEnabled,
                    onSelect = { if (remoteControlEnabled) viewOnly = it else openAccessibilitySettings(context) },
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                SharingOption(
                    label = stringResource(Res.string.host_share_device_audio),
                    selected = shareAudio,
                    onSelect = { shareAudio = it },
                )
            }
        },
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
        if (running.running) {
            EmbeddedHostInvitationButton()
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
        // Before sharing, the sheet already says what sharing does; the hint is about the
        // invitation, which only exists once sharing is on.
        if (running.running) {
            Text(
                text = stringResource(
                    when (running.audioSharing) {
                        HostAudioSharing.Off -> Res.string.host_sharing_video_only
                        HostAudioSharing.Starting -> Res.string.host_starting_device_audio
                        HostAudioSharing.Active -> Res.string.host_sharing_device_audio
                        HostAudioSharing.Unavailable -> Res.string.host_device_audio_unavailable
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(hostOnboardingFooterHint()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SharingOption(label: String, selected: Boolean, onSelect: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = onSelect)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = null)
        Text(label)
    }
}

private fun launchScreenCapture(context: Context, launcher: ActivityResultLauncher<Intent>, allowControl: Boolean) {
    val manager = context.getSystemService(MediaProjectionManager::class.java)
    val intent = if (allowControl && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
    } else {
        manager.createScreenCaptureIntent()
    }
    launcher.launch(intent)
}

private suspend fun startAndroidHost(
    context: Context,
    resultCode: Int,
    resultData: Intent,
    liveNotification: Boolean,
    shareAudio: Boolean,
    allowControl: Boolean,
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
            shareAudio = shareAudio,
            allowControl = allowControl,
            mdnsAdvertise = connectivity.mdnsDiscovery,
            advertiseHostName = connectivity.relayDeviceName?.takeIf { it.isNotBlank() } ?: thisDeviceName(),
        )
    context.startForegroundService(intent)
}
