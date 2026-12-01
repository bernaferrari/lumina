package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.NativeVideoOverlay
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import org.jetbrains.compose.resources.stringResource

private val EmptyStateBodyWidth = 360.dp

@Composable
internal fun NativeVideoInterruptionOverlay(
    nativeVideo: NativeDeckVideo,
    videoStalled: Boolean,
    onEnableVideo: () -> Unit,
    onRetryVideo: (() -> Unit)?,
    onRetry: () -> Unit,
    onLeave: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val l10nConnectionInterrupted = stringResource(Res.string.session_connection_interrupted)
    val l10nVideoIsTurnedOff2 = stringResource(Res.string.sui_native_video_turned_off)
    val l10nVideoInterrupted = stringResource(Res.string.session_video_interrupted)
    val l10nUpdatingVideo = stringResource(Res.string.session_updating_video)
    val l10nTurnVideoOn = stringResource(Res.string.session_turn_video_on)

    Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Text(
                when {
                    !nativeVideo.connected -> nativeVideo.status(videoStalled)?.asString() ?: l10nConnectionInterrupted
                    !nativeVideo.enabled -> l10nVideoIsTurnedOff2
                    else -> l10nVideoInterrupted
                },
                modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
            )
            if (nativeVideo.connected && !nativeVideo.enabled) {
                Text(
                    stringResource(Res.string.ui_keyboard_and_desktop_controls_remain_availabl_6968f5),
                    modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = colors.onSurfaceVariant,
                )
                OmarchyButton(onClick = onEnableVideo, enabled = !nativeVideo.changing) {
                    Text(if (nativeVideo.changing) l10nUpdatingVideo else l10nTurnVideoOn)
                }
            } else {
                if (nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.CONNECTING ||
                    nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.NEGOTIATING ||
                    nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.RECONNECTING
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    OmarchyButton(onClick = onRetryVideo ?: onRetry) {
                        Text(stringResource(Res.string.session_reconnect))
                    }
                }
                if (!nativeVideo.connected && onLeave != null) {
                    OmarchyTextButton(onClick = onLeave) {
                        Text(stringResource(Res.string.session_exit_session))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SoftwareVideoPlaceholderOverlay(
    videoStalled: Boolean,
    retryVideoReconnectsSession: Boolean,
    onRetryVideo: (() -> Unit)?,
    videoOnly: Boolean,
    onLeave: (() -> Unit)?,
    videoWanted: Boolean,
    companionSupported: Boolean,
    onEnableVideo: () -> Unit,
    pairing: Boolean,
    error: String?,
    stream: SunshineStreamState,
    paired: Boolean,
    onRetry: () -> Unit,
    onShowPairingSetup: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val l10nThePictureStoppedUpdating = stringResource(Res.string.session_the_picture_stopped_updating_controls_still)
    val l10nThePictureStoppedUpdating2 = stringResource(Res.string.session_the_picture_stopped_updating_but_every)
    val l10nReconnect = stringResource(Res.string.session_reconnect)
    val l10nRetryVideo = stringResource(Res.string.session_retry_video)
    val l10nScreenConnectionUnavailable = stringResource(Res.string.session_screen_connection_unavailable)
    val l10nVideoInterrupted = stringResource(Res.string.session_video_interrupted)
    val l10nTheStreamStopped = stringResource(Res.string.session_the_stream_stopped)
    val l10nPairWithSunshine = stringResource(Res.string.session_pair_with_sunshine)
    val l10nOnceSoThisDevice = stringResource(Res.string.session_once_so_this_device_can_see)

    Surface(color = colors.background.copy(alpha = .94f), modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            val failure = error ?: stream.error
            when {
                videoStalled -> {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff, null, Modifier.size(LuminaIconSize.Hero))
                    Text(
                        stringResource(Res.string.session_video_interrupted),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        if (retryVideoReconnectsSession) {
                            l10nThePictureStoppedUpdating
                        } else {
                            l10nThePictureStoppedUpdating2
                        },
                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = colors.onSurfaceVariant,
                    )
                    onRetryVideo?.let { retry ->
                        OmarchyButton(onClick = retry) {
                            Text(if (retryVideoReconnectsSession) l10nReconnect else l10nRetryVideo)
                        }
                    }
                    if (videoOnly && onLeave != null) {
                        OmarchyTextButton(onClick = onLeave) {
                            Text(stringResource(Res.string.session_exit_session))
                        }
                    }
                }
                !videoWanted -> {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Monitor, null, Modifier.size(LuminaIconSize.Hero))
                    Text(stringResource(Res.string.ui_video_is_off_78d58e), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(videoOffEmptyStateBody(companionSupported)),
                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = colors.onSurfaceVariant,
                    )
                    OmarchyButton(onClick = onEnableVideo) { Text(stringResource(Res.string.ui_turn_on_video_ccdbfc)) }
                }
                pairing -> {
                    com.lumina.ui.components.LuminaLoadingIndicator(size = 24.dp)
                    Text(stringResource(Res.string.ui_waiting_for_pairing_ddef1c))
                }
                failure != null || stream.phase == SunshineStreamPhase.FAILED -> {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff, null, Modifier.size(LuminaIconSize.Hero))
                    Text(
                        if (videoOnly) l10nScreenConnectionUnavailable else l10nVideoInterrupted,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        failure ?: l10nTheStreamStopped,
                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = colors.onSurfaceVariant,
                    )
                    // Retry is the way out, so it is the filled button, unless setting up
                    // screen viewing is (then that one is, and Retry steps back to text).
                    val needsSetup = !paired && failure?.contains("pair", ignoreCase = true) == true
                    if (needsSetup) {
                        OmarchyTextButton(onClick = onRetry) { Text(stringResource(Res.string.ui_retry_connection_eccee4)) }
                    } else {
                        OmarchyButton(onClick = onRetry) { Text(stringResource(Res.string.ui_retry_connection_eccee4)) }
                    }
                    if (needsSetup) {
                        OmarchyButton(onClick = {
                            onShowPairingSetup()
                        }) { Text(stringResource(Res.string.ux_screen_setup)) }
                    }
                    if (videoOnly && onLeave != null) {
                        OmarchyTextButton(onClick = onLeave) {
                            Text(stringResource(Res.string.session_exit_session))
                        }
                    }
                }
                // Not paired yet is a step to take, not a failure.
                !paired -> {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ScreenShare, null, Modifier.size(LuminaIconSize.Hero))
                    Text(
                        if (videoOnly) l10nPairWithSunshine else stringResource(Res.string.ux_screen_setup),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (videoOnly) {
                            l10nOnceSoThisDevice
                        } else {
                            stringResource(
                                Res.string.ux_screen_setup_body,
                            )
                        },
                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = colors.onSurfaceVariant,
                    )
                    OmarchyButton(onClick = { onShowPairingSetup() }) { Text(stringResource(Res.string.ux_screen_setup)) }
                }
                else -> {
                    com.lumina.ui.components.LuminaLoadingIndicator(size = 24.dp)
                    Text(stringResource(Res.string.ui_connecting_video_96cddc), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.CollapsedRemoteControlsOverlay(
    keyboardGate: StreamKeyboardGate,
    keyboardStateDescription: String,
    localizedKeyboard: String,
    l10nShowWindowControls: String,
    l10nExitFullScreen: String,
    immersive: Boolean,
    onOpenKeyboard: () -> Unit,
    onExpandControls: () -> Unit,
    onExitImmersive: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    Surface(
        onClick = onOpenKeyboard,
        enabled = keyboardGate.enabled,
        shape = LuminaCorners.Pane,
        color = colors.surface.copy(alpha = .94f),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp).size(48.dp).semantics {
            if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard, localizedKeyboard, Modifier.size(LuminaIconSize.Large))
        }
    }
    // Controls open OVER the picture (RVW-T): immersive survives them,
    // and leaving full screen stays its own explicit action.
    Row(
        Modifier.align(Alignment.BottomEnd).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            onClick = onExpandControls,
            shape = LuminaCorners.Pane,
            color = colors.surface.copy(alpha = .94f),
            border = BorderStroke(1.dp, colors.outlineVariant),
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.ChevronUp,
                    l10nShowWindowControls,
                    Modifier.size(LuminaIconSize.Large),
                )
            }
        }
        if (immersive) {
            Surface(
                onClick = onExitImmersive,
                shape = LuminaCorners.Pane,
                color = colors.surface.copy(alpha = .94f),
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.FullscreenExit,
                        l10nExitFullScreen,
                        Modifier.size(LuminaIconSize.Large),
                    )
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.StreamStatusOverlay(
    audioError: String?,
    inputInterruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption?,
    onDismissInputInterruption: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    Box(Modifier.align(Alignment.TopCenter)) {
        NativeVideoOverlay(Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                audioError?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onErrorContainer,
                        modifier = Modifier.background(colors.errorContainer).padding(12.dp),
                    )
                }
                inputInterruption?.let { interruption ->
                    LiteralInputInterruptionLine(interruption = interruption, onDismiss = onDismissInputInterruption)
                }
            }
        }
    }
}

@Composable
internal fun SunshinePairingDialog(
    pairing: Boolean,
    pairingPin: String?,
    host: String?,
    error: String?,
    onDismiss: () -> Unit,
    onPair: () -> Unit,
    onCancelPair: () -> Unit,
) {
    OmarchyAlertDialog(
        onDismissRequest = { if (!pairing) onDismiss() },
        title = { Text(stringResource(Res.string.ux_screen_setup)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pairingPin == null) {
                    Text(stringResource(Res.string.ux_screen_pair_body, host ?: stringResource(Res.string.msg_your_computer)))
                } else {
                    // Say exactly where the PIN goes: Sunshine's own web page, on the other computer.
                    Text(
                        if (host != null) {
                            stringResource(Res.string.sui_sunshine_pin_where_host, host)
                        } else {
                            stringResource(Res.string.sui_sunshine_pin_where)
                        },
                    )
                    Text(pairingPin, style = MaterialTheme.typography.displaySmall.copy(letterSpacing = 6.sp))
                    com.lumina.ui.components.home.MonoBlock("https://localhost:47990/pin")
                    Text(
                        stringResource(Res.string.ui_lumina_continues_by_itself_once_the_pin_is_ac_19d67b),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            OmarchyTextButton(onClick = onPair, enabled = !pairing && pairingPin == null) {
                Text(stringResource(if (pairing) Res.string.ux_pairing_busy else Res.string.ux_start_pairing))
            }
        },
        dismissButton = {
            OmarchyTextButton(onClick = {
                onCancelPair()
                onDismiss()
            }) { Text(stringResource(Res.string.cancel)) }
        },
    )
}
