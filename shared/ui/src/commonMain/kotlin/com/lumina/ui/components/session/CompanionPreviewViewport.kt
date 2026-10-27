package com.lumina.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionPreview
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.render.SunshineVideoSurface
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.stringResource

/** A persistent desktop viewport. Enlarging never removes the remote below it. */
@Composable
internal fun CompanionPreviewViewport(
    preview: DesktopCompanionPreview?,
    focused: DesktopCompanionWindow?,
    loading: Boolean,
    error: String?,
    available: Boolean,
    expanded: Boolean,
    onRefresh: () -> Unit,
    onExpand: () -> Unit,
    sunshineController: SunshineStreamController? = null,
    sunshineState: SunshineStreamState = SunshineStreamState(),
    sunshineIdentityAvailable: Boolean = false,
    sunshinePairing: Boolean = false,
    sunshinePairingPin: String? = null,
    sunshineHost: String? = null,
    sunshineError: String? = null,
    onProbeSunshine: () -> Unit = {},
    onBeginSunshinePairing: () -> Unit = {},
    onCancelSunshinePairing: () -> Unit = {},
    onStartSunshine: () -> Unit = {},
    onStopSunshine: () -> Unit = {},
    inputEnabled: Boolean = false,
    pointerMode: SunshinePointerMode = SunshinePointerMode.Trackpad,
    liveTransform: SunshineViewportTransform = SunshineViewportTransform(),
    onLiveTransform: (SunshineViewportTransform) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val l10nYourComputer = stringResource(Res.string.session_your_computer)
    val l10nPreparingLiveScreen = stringResource(Res.string.session_preparing_live_screen)
    val l10nConnectingToSunshine = stringResource(Res.string.session_connecting_to_sunshine)
    val l10nStillPreviewOf = stringResource(Res.string.session_still_preview_of)
    val l10nLoadingPreview = stringResource(Res.string.session_loading_preview)
    val l10nControlsWithoutVideo = stringResource(Res.string.session_controls_without_video)
    val l10nPreviewUnavailableMoreRefresh = stringResource(Res.string.session_preview_unavailable_more_refresh_preview)
    val l10nNoWindowPreview = stringResource(Res.string.session_no_window_preview)
    val l10nLive = stringResource(Res.string.session_live)
    val l10nConnecting = stringResource(Res.string.session_connecting)
    val l10nStop = stringResource(Res.string.session_stop)
    val l10nGoLive = stringResource(Res.string.session_go_live)
    val l10nSmallerPreview = stringResource(Res.string.session_smaller_preview)
    val l10nLargerPreview = stringResource(Res.string.session_larger_preview)
    val l10nLuminaWillCreateA = stringResource(Res.string.session_lumina_will_create_a_pin_and)
    val l10nEnterThisPinIn = stringResource(Res.string.session_enter_this_pin_in_sunshine_at)
    val l10nPairing = stringResource(Res.string.session_pairing)
    val l10nBeginPairing = stringResource(Res.string.session_begin_pairing)
    val localizedPreviewOptions = stringResource(Res.string.ui_preview_options_25285f)

    val colors = MaterialTheme.colorScheme
    val current = focused != null && preview?.windowAddress == focused.address
    val image = remember(preview) { preview?.asset?.let(::decodeCompanionPreview) }
    var zoom by remember(focused?.address, expanded) { mutableStateOf(1f) }
    var pan by remember(focused?.address, expanded) { mutableStateOf(Offset.Zero) }
    var displaySize by remember { mutableStateOf(Size.Zero) }
    val videoSize = Size(
        sunshineState.width.takeIf { it > 0 }?.toFloat() ?: 1280f,
        sunshineState.height.takeIf { it > 0 }?.toFloat() ?: 720f,
    )
    var previewOptions by remember { mutableStateOf(false) }
    var pairingDialog by rememberSaveable { mutableStateOf(false) }
    val pairingHost = sunshineHost?.let(::displaySunshineHost) ?: l10nYourComputer
    LaunchedEffect(sunshineIdentityAvailable) {
        if (sunshineIdentityAvailable) pairingDialog = false
    }
    val live =
        sunshineController != null && sunshineState.phase != SunshineStreamPhase.IDLE && sunshineState.phase != SunshineStreamPhase.FAILED
    val streaming = sunshineState.phase == SunshineStreamPhase.STREAMING
    LaunchedEffect(displaySize, videoSize) {
        onLiveTransform(
            liveTransform.copy(pan = SunshineViewportMath.clampPan(displaySize, videoSize, liveTransform.zoom, liveTransform.pan)),
        )
    }
    Column(modifier.fillMaxWidth().border(1.dp, colors.onSurface.copy(alpha = .14f)).background(colors.background)) {
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .onSizeChanged { displaySize = Size(it.width.toFloat(), it.height.toFloat()) }
                .then(
                    if (streaming && inputEnabled) {
                        Modifier.sunshineGestures(
                            mode = pointerMode,
                            displaySize = displaySize,
                            videoSize = videoSize,
                            transform = liveTransform,
                            onTransform = onLiveTransform,
                            onInput = { gesture -> gesture.toSunshineInput()?.let { sunshineController?.sendInput(it) } },
                        )
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (live) {
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val ratio = if (sunshineState.width > 0 && sunshineState.height > 0) {
                        sunshineState.width.toFloat() / sunshineState.height
                    } else {
                        16f / 9f
                    }
                    val videoWidth = minOf(maxWidth, maxHeight * ratio)
                    SunshineVideoSurface(
                        controller = sunshineController,
                        modifier = Modifier.size(videoWidth, videoWidth / ratio),
                        viewportZoom = liveTransform.zoom,
                        viewportPanX = liveTransform.pan.x,
                        viewportPanY = liveTransform.pan.y,
                        videoWidth = sunshineState.width.takeIf { it > 0 } ?: 1280,
                        videoHeight = sunshineState.height.takeIf { it > 0 } ?: 720,
                    )
                }
                if (sunshineState.phase != SunshineStreamPhase.STREAMING) {
                    Text(
                        if (sunshineState.phase ==
                            SunshineStreamPhase.WAITING_FOR_SURFACE
                        ) {
                            l10nPreparingLiveScreen
                        } else {
                            l10nConnectingToSunshine
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    )
                }
            } else if (current && image != null) {
                Image(
                    image,
                    l10nStillPreviewOf.fill(windowAppName(focused.app)),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().pointerInput(expanded, focused.address) {
                        if (expanded) {
                            detectTransformGestures { _, delta, scale, _ ->
                                zoom = (zoom * scale).coerceIn(1f, 4f)
                                val limitX = size.width * (zoom - 1f) / 2f
                                val limitY = size.height * (zoom - 1f) / 2f
                                pan = Offset((pan.x + delta.x).coerceIn(-limitX, limitX), (pan.y + delta.y).coerceIn(-limitY, limitY))
                            }
                        } else {
                            detectTapGestures(onTap = { onExpand() })
                        }
                    }.graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = pan.x
                        translationY = pan.y
                    },
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Monitor, null, Modifier.size(24.dp), tint = colors.primary)
                    Text(
                        when {
                            loading -> l10nLoadingPreview
                            !available -> l10nControlsWithoutVideo
                            error != null -> l10nPreviewUnavailableMoreRefresh
                            else -> l10nNoWindowPreview
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).align(Alignment.BottomCenter))
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (live) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        Modifier.size(6.dp),
                        shape = RoundedCornerShape(3.dp),
                        color = if (streaming) colors.primary else colors.onSurfaceVariant,
                    ) {
                    }
                    Text(
                        if (streaming) l10nLive else l10nConnecting,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    stringResource(Res.string.ui_preview_324b13),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (sunshineIdentityAvailable) {
                OmarchyTextButton(
                    onClick = if (live) onStopSunshine else onStartSunshine,
                    enabled = if (live) true else !loading && sunshineState.phase != SunshineStreamPhase.CONNECTING,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(
                        if (live) {
                            com.lumina.ui.components.home.OmarchyHomeIcons.Stop
                        } else {
                            com.lumina.ui.components.home.OmarchyHomeIcons.Play
                        },
                        null,
                        Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (live) l10nStop else l10nGoLive, style = MaterialTheme.typography.labelMedium)
                }
            } else {
                OmarchyTextButton(onClick = {
                    pairingDialog = true
                    onProbeSunshine()
                }, enabled = !sunshinePairing, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.ui_set_up_video_e8f995), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (!inputEnabled) {
                Box {
                    IconButton(onClick = {
                        previewOptions = true
                    }) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, localizedPreviewOptions, Modifier.size(20.dp)) }
                    OmarchyDropdownMenu(expanded = previewOptions, onDismissRequest = { previewOptions = false }) {
                        if (!live) {
                            OmarchyDropdownMenuItem(
                                text = { Text(stringResource(Res.string.ui_refresh_preview_5b529a)) },
                                enabled = available && focused != null && !loading,
                                onClick = {
                                    previewOptions = false
                                    onRefresh()
                                },
                            )
                        }
                        if (!inputEnabled) {
                            OmarchyDropdownMenuItem(
                                text = { Text(if (expanded) l10nSmallerPreview else l10nLargerPreview) },
                                onClick = {
                                    previewOptions = false
                                    onExpand()
                                },
                            )
                        }
                        if (!live && expanded && image != null) {
                            OmarchyDropdownMenuItem(text = {
                                Text(stringResource(Res.string.ui_zoom_in_0e47f0))
                            }, enabled = zoom < 4f, onClick = {
                                zoom = (zoom + .5f).coerceAtMost(4f)
                                previewOptions =
                                    false
                            })
                            OmarchyDropdownMenuItem(text = {
                                Text(stringResource(Res.string.ui_fit_preview_52f001))
                            }, enabled = zoom > 1f, onClick = {
                                zoom = 1f
                                pan = Offset.Zero
                                previewOptions =
                                    false
                            })
                        }
                        if (live && inputEnabled) {
                            OmarchyDropdownMenuItem(
                                text = { Text(stringResource(Res.string.companion_fit_desktop)) },
                                enabled = liveTransform.zoom > 1f,
                                onClick = {
                                    onLiveTransform(SunshineViewportTransform())
                                    previewOptions = false
                                },
                            )
                        }
                    }
                }
            }
        }
        val streamErrors = listOfNotNull(sunshineError, sunshineState.error).distinct()
        var showStreamError by remember { mutableStateOf(false) }
        if (streamErrors.isNotEmpty()) {
            OmarchyTextButton(onClick = { showStreamError = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Info, null, Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.ui_screen_sharing_unavailable_f4f7a9), style = MaterialTheme.typography.labelMedium)
            }
        }
        if (showStreamError && streamErrors.isNotEmpty()) {
            OmarchyAlertDialog(
                onDismissRequest = { showStreamError = false },
                title = { Text(stringResource(Res.string.ui_screen_sharing_74dc20)) },
                text = { Text(streamErrors.joinToString("\n\n")) },
                confirmButton = {
                    OmarchyTextButton(onClick = { showStreamError = false }) { Text(stringResource(Res.string.settings_done)) }
                },
            )
        }
    }
    if (pairingDialog) {
        OmarchyAlertDialog(
            onDismissRequest = { if (!sunshinePairing) pairingDialog = false },
            title = { Text(stringResource(Res.string.ui_pair_sunshine_4ee945)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (sunshinePairingPin ==
                            null
                        ) {
                            l10nLuminaWillCreateA.fill(pairingHost)
                        } else {
                            l10nEnterThisPinIn.fill(pairingHost)
                        },
                    )
                    sunshinePairingPin?.let { Text(it, style = MaterialTheme.typography.displaySmall, color = colors.primary) }
                    sunshineError?.let { Text(it, color = colors.error) }
                }
            },
            confirmButton = {
                OmarchyTextButton(onClick = onBeginSunshinePairing, enabled = !sunshinePairing && sunshinePairingPin == null) {
                    Text(if (sunshinePairing) l10nPairing else l10nBeginPairing)
                }
            },
            dismissButton = {
                OmarchyTextButton(onClick = {
                    onCancelSunshinePairing()
                    pairingDialog = false
                }) { Text(stringResource(Res.string.cancel)) }
            },
        )
    }
}

private fun displaySunshineHost(endpoint: String): String {
    val value = endpoint.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
    if (value.startsWith('[')) return "[${value.substringBefore(']').removePrefix("[")}]"
    return if (value.count { it == ':' } == 1) value.substringBefore(':') else value
}
