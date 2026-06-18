package com.luminaflex.ui.viewmodel

import com.luminaflex.domain.model.AdaptiveStreamTuner
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.CollaboratorCursor
import com.luminaflex.engine.protocol.FileTransferProgress
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.plugins.SessionPluginCoordinator
import com.luminaflex.ui.platform.observeLocalClipboardChanges
import com.luminaflex.ui.platform.writeClipboardText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
internal class SessionEngineObserver(
    private val scope: CoroutineScope,
    private val pluginCoordinator: SessionPluginCoordinator,
    private val onMetrics: suspend (StreamMetrics) -> Unit,
    private val onFrame: suspend (VideoFrame, List<ViewportPreset>, ViewportPreset) -> Unit,
    private val onDisplays: suspend (List<com.luminaflex.domain.model.RemoteDisplay>) -> Unit,
    private val onClipboardPreview: suspend (String, Boolean) -> Unit,
    private val onFileTransfer: suspend (String?, FileTransferProgress?) -> Unit,
    private val onCollabCursor: suspend (CollaboratorCursor) -> Unit,
    private val onClipboardSyncActive: suspend (Boolean) -> Unit,
    private val onRemoteAudio: suspend (AudioFrame) -> Unit,
) {
    private var clipboardSyncJob: Job? = null
    private var lastLocalClipboardSent: String? = null
    private var lastRemoteClipboardReceived: String? = null
    private var suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST

    fun observe(
        protocolEngine: ProtocolEngine,
        adaptiveQualityEnabled: Boolean,
        adaptiveTuner: AdaptiveStreamTuner?,
        lastAdaptiveTuneMsProvider: () -> Long,
        lastAdaptiveTuneMsUpdater: (Long) -> Unit,
        currentViewportPreset: () -> ViewportPreset,
        onStreamQualityLabel: suspend (String) -> Unit,
    ) {
        scope.launch {
            protocolEngine.observeMetrics().collectLatest { metrics ->
                onMetrics(metrics)
                if (adaptiveQualityEnabled) {
                    maybeTuneStreamQuality(
                        protocolEngine = protocolEngine,
                        metrics = metrics,
                        tuner = adaptiveTuner,
                        lastAdaptiveTuneMsProvider = lastAdaptiveTuneMsProvider,
                        lastAdaptiveTuneMsUpdater = lastAdaptiveTuneMsUpdater,
                        onStreamQualityLabel = onStreamQualityLabel,
                    )
                }
            }
        }
        scope.launch {
            protocolEngine.observeVideoFrames().collectLatest { frame ->
                val streamPreset = if (frame.height > frame.width) {
                    ViewportPreset.matchStream(frame.width, frame.height)
                } else {
                    null
                }
                val presets = buildAvailablePresets(streamPreset)
                val resolved = resolveActivePreset(currentViewportPreset(), streamPreset)
                onFrame(frame, presets, resolved)
                pluginCoordinator.onFrameCaptured(frame.width, frame.height)
            }
        }
        scope.launch {
            protocolEngine.observeDisplays().collectLatest { displays ->
                onDisplays(displays)
            }
        }
        scope.launch {
            protocolEngine.observeClipboard().collectLatest { text ->
                applyRemoteClipboard(text, showToast = true, onClipboardPreview)
            }
        }
        startLocalClipboardSync(protocolEngine)
        scope.launch {
            protocolEngine.observeFileTransferProgress().collectLatest { progress ->
                onFileTransfer(formatFileTransferProgress(progress), progress)
            }
        }
        scope.launch {
            protocolEngine.observeCollaboratorCursors().collectLatest { cursor ->
                onCollabCursor(cursor)
            }
        }
        scope.launch {
            protocolEngine.observeRemoteAudio().collectLatest { frame ->
                onRemoteAudio(frame)
            }
        }
        scope.launch {
            protocolEngine.observeCollaboratorParticipants().collectLatest { participant ->
                if (!participant.joined) {
                    onCollabCursor(
                        CollaboratorCursor(
                            participantId = participant.participantId,
                            name = participant.name,
                            x = 0f,
                            y = 0f,
                            active = false,
                        ),
                    )
                }
            }
        }
    }

    fun stopClipboardSync() {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        lastLocalClipboardSent = null
        lastRemoteClipboardReceived = null
        suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST
    }

    private fun startLocalClipboardSync(protocolEngine: ProtocolEngine) {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = scope.launch {
            observeLocalClipboardChanges().collectLatest { text ->
                if (Clock.System.now() < suppressLocalClipboardSyncUntil) return@collectLatest
                if (text == lastRemoteClipboardReceived || text == lastLocalClipboardSent) return@collectLatest
                lastLocalClipboardSent = text
                protocolEngine.sendClipboard(ClipboardPayload(text = text))
            }
        }
        scope.launch { onClipboardSyncActive(true) }
    }

    private suspend fun applyRemoteClipboard(
        text: String,
        showToast: Boolean,
        onClipboardPreview: suspend (String, Boolean) -> Unit,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        lastRemoteClipboardReceived = trimmed
        lastLocalClipboardSent = trimmed
        suppressLocalClipboardSyncUntil = Clock.System.now() + 2.seconds
        writeClipboardText(trimmed)
        onClipboardPreview(trimmed.take(80), showToast)
    }

    private suspend fun maybeTuneStreamQuality(
        protocolEngine: ProtocolEngine,
        metrics: StreamMetrics,
        tuner: AdaptiveStreamTuner?,
        lastAdaptiveTuneMsProvider: () -> Long,
        lastAdaptiveTuneMsUpdater: (Long) -> Unit,
        onStreamQualityLabel: suspend (String) -> Unit,
    ) {
        val activeTuner = tuner ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastAdaptiveTuneMsProvider() < 3_000) return
        lastAdaptiveTuneMsUpdater(now)

        val tuned = activeTuner.tune(metrics) ?: return
        protocolEngine.sendStreamConfig(
            maxWidth = tuned.resolution.width,
            maxHeight = tuned.resolution.height,
            bitrateKbps = tuned.targetBitrateKbps,
            maxFps = tuned.targetFps,
            colorSpace = tuned.colorSpace.name,
        )
        onStreamQualityLabel("${tuned.label} · ${tuned.resolution.width}×${tuned.resolution.height}")
    }

    private fun buildAvailablePresets(streamPreset: ViewportPreset?): List<ViewportPreset> =
        buildList {
            addAll(ViewportPreset.defaults)
            streamPreset?.let { add(it) }
        }.distinctBy { it.id }

    private fun resolveActivePreset(
        current: ViewportPreset,
        streamPreset: ViewportPreset?,
    ): ViewportPreset = when {
        current.id == ViewportPreset.Full.id -> current
        current.id == "match_stream" && streamPreset != null -> streamPreset
        else -> current
    }
}

internal fun formatFileTransferProgress(progress: FileTransferProgress): String {
    val total = progress.totalBytes
    val transferred = progress.bytesTransferred
    if (total > 0) {
        val percent = (transferred * 100 / total).coerceIn(0, 100)
        return "$percent% · ${formatBytes(transferred)} of ${formatBytes(total)}"
    }
    return formatBytes(transferred)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}