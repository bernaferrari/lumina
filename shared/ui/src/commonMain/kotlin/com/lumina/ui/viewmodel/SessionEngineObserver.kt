package com.lumina.ui.viewmodel

import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ChatMessage
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.HostIdleObservation
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.ClipboardContent
import com.lumina.ui.platform.observeLocalClipboardChanges
import com.lumina.ui.platform.writeClipboardContent
import com.lumina.ui.platform.writeClipboardText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

internal class SessionEngineObserver(
    private val scope: CoroutineScope,
    private val onFrameCaptured: suspend (Int, Int) -> Unit,
    private val onMetrics: suspend (StreamMetrics) -> Unit,
    private val onHostIdle: suspend (HostIdleObservation) -> Unit,
    private val onFrame: suspend (VideoFrame, List<ViewportPreset>, ViewportPreset, SessionFramePublication.Lease) -> Unit,
    private val onDisplays: suspend (List<com.lumina.domain.model.RemoteDisplay>) -> Unit,
    private val onClipboardPreview: suspend (String, Boolean) -> Unit,
    private val onFileTransfer: suspend (ProtocolEngine, List<FileTransferProgress>) -> Unit,
    private val onRemoteAudio: suspend (AudioFrame) -> Unit,
    private val onCollabCursor: suspend (CollaboratorCursor) -> Unit,
    private val onClipboardSyncActive: suspend (Boolean) -> Unit,
    private val onChat: suspend (ChatMessage) -> Unit,
    private val onRemoteCursor: suspend (com.lumina.engine.protocol.RemoteCursor?) -> Unit = {},
    private val onConnectionEvent: suspend (ProtocolEngine, ConnectionEvent) -> Unit,
    private val framePublication: SessionFramePublication = SessionFramePublication(),
) {
    private var observationJob: Job? = null
    private var controlObservationJob: Job? = null
    private var observedControlEngine: ProtocolEngine? = null
    private var clipboardSyncJob: Job? = null
    private var lastLocalClipboardSent: String? = null
    private var lastRemoteClipboardReceived: String? = null
    private var lastLocalImageHash: Int? = null
    private var lastRemoteImageHash: Int? = null
    private var suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST

    /**
     * Preset-list cache for the frame collector. The available presets depend
     * only on the stream preset, but the collector runs per frame (up to 60fps);
     * skipping [buildAvailablePresets] while the stream preset is unchanged
     * avoids a buildList + distinctBy allocation on every frame.
     */
    private var lastStreamPreset: ViewportPreset? = null
    private var lastPresets: List<ViewportPreset>? = null

    fun observe(protocolEngine: ProtocolEngine, currentViewportPreset: () -> ViewportPreset) {
        stopMediaObserving()
        startControlObservation(protocolEngine)
        val frameLease = framePublication.begin()
        val parent = SupervisorJob(scope.coroutineContext[Job])
        observationJob = parent
        // The observer owns its collectors on Default: the handed-in VM scope is
        // Main-confined, and frame/metrics collection must not contend with UI work.
        val observationScope = CoroutineScope(parent + Dispatchers.Default)
        observationScope.launch {
            protocolEngine.observeRemoteCursor().collect { onRemoteCursor(it) }
        }
        observationScope.launch {
            protocolEngine.observeMetrics().collectLatest { metrics ->
                onMetrics(metrics)
            }
        }
        observationScope.launch {
            // Plain collect, not collectLatest: every heartbeat event must
            // be receipt-stamped — cancelling an in-flight stamp because the
            // next heartbeat arrived would drop receipts.
            protocolEngine.observeHostIdle().collect { observation ->
                onHostIdle(observation)
            }
        }
        observationScope.launch {
            protocolEngine.observeVideoFrames().collectLatest { frame ->
                if (!frameLease.isCurrent) return@collectLatest
                val streamPreset =
                    if (frame.height > frame.width) {
                        ViewportPreset.matchStream(frame.width, frame.height)
                    } else {
                        null
                    }
                val presets =
                    if (streamPreset == lastStreamPreset && lastPresets != null) {
                        lastPresets!!
                    } else {
                        buildAvailablePresets(streamPreset).also {
                            lastStreamPreset = streamPreset
                            lastPresets = it
                        }
                    }
                val resolved = resolveActivePreset(currentViewportPreset(), streamPreset)
                onFrame(frame, presets, resolved, frameLease)
                if (frameLease.isCurrent && frame.isDecodedPicture) onFrameCaptured(frame.width, frame.height)
            }
        }
        observationScope.launch {
            protocolEngine.observeDisplays().collectLatest { displays ->
                onDisplays(displays)
            }
        }
        observationScope.launch {
            // The host sends whatever it last copied the moment we connect. That is old news:
            // writing it would clobber what was copied on this device, so only changes count.
            val connectedAt = Clock.System.now()
            var first = true
            protocolEngine.observeClipboard().collectLatest { payload ->
                val initialSnapshot = first && Clock.System.now() - connectedAt < 3.seconds
                first = false
                if (initialSnapshot) {
                    lastRemoteClipboardReceived = payload.text?.trim()
                    return@collectLatest
                }
                // Already here: a repeat, or the host echoing what this device just sent.
                val text = payload.text?.trim()
                if (text != null && (text == lastRemoteClipboardReceived || text == lastLocalClipboardSent)) return@collectLatest
                applyRemoteClipboard(payload, showToast = true, onClipboardPreview)
            }
        }
        startLocalClipboardSync(protocolEngine, observationScope)
        observationScope.launch {
            protocolEngine.observeCollaboratorCursors().collectLatest { cursor ->
                onCollabCursor(cursor)
            }
        }
        observationScope.launch {
            protocolEngine.observeRemoteAudio().collectLatest { frame ->
                onRemoteAudio(frame)
            }
        }
        observationScope.launch {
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
        observationScope.launch {
            protocolEngine.observeChat().collectLatest { message ->
                onChat(message)
            }
        }
    }

    /** Control-only sessions still observe connection recovery and file transfers. */
    fun observeConnectionEvents(protocolEngine: ProtocolEngine) {
        stopMediaObserving()
        startControlObservation(protocolEngine)
    }

    private fun startControlObservation(protocolEngine: ProtocolEngine) {
        if (observedControlEngine === protocolEngine && controlObservationJob?.isActive == true) return
        controlObservationJob?.cancel()
        observedControlEngine = protocolEngine
        val parent = SupervisorJob(scope.coroutineContext[Job])
        controlObservationJob = parent
        val observationScope = CoroutineScope(parent + Dispatchers.Default)
        observationScope.launch {
            protocolEngine.observeConnectionEvents().collect { event ->
                onConnectionEvent(protocolEngine, event)
            }
        }
        observationScope.launch {
            protocolEngine.observeFileTransfers().collect { transfers ->
                onFileTransfer(protocolEngine, transfers)
            }
        }
    }

    fun stopObserving() {
        stopMediaObserving()
        controlObservationJob?.cancel()
        controlObservationJob = null
        observedControlEngine = null
    }

    private fun stopMediaObserving() {
        framePublication.retire()
        observationJob?.cancel()
        observationJob = null
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        lastLocalClipboardSent = null
        lastRemoteClipboardReceived = null
        lastLocalImageHash = null
        lastRemoteImageHash = null
        suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST
    }

    /** True when no engine observation is currently attached. Test-visible on purpose. */
    fun hasNoActiveObservation(): Boolean = observationJob == null && controlObservationJob == null

    private fun startLocalClipboardSync(protocolEngine: ProtocolEngine, observationScope: CoroutineScope) {
        clipboardSyncJob?.cancel()
        clipboardSyncJob =
            observationScope.launch {
                observeLocalClipboardChanges().collectLatest { content ->
                    if (Clock.System.now() < suppressLocalClipboardSyncUntil) return@collectLatest
                    when (content) {
                        is ClipboardContent.Text -> {
                            val text = content.value.trim()
                            if (text.isEmpty()) return@collectLatest
                            if (text == lastRemoteClipboardReceived || text == lastLocalClipboardSent) {
                                return@collectLatest
                            }
                            lastLocalClipboardSent = text
                            lastRemoteClipboardReceived = null
                            lastLocalImageHash = null
                            protocolEngine.sendClipboard(ClipboardPayload(text = text))
                        }
                        is ClipboardContent.Image -> {
                            val hash = content.bytes.contentHashCode()
                            if (hash == lastRemoteImageHash || hash == lastLocalImageHash) {
                                return@collectLatest
                            }
                            lastLocalImageHash = hash
                            lastLocalClipboardSent = null
                            protocolEngine.sendClipboard(
                                ClipboardPayload(
                                    imageBytes = content.bytes,
                                    imageMimeType = content.mimeType,
                                ),
                            )
                        }
                    }
                }
            }
        observationScope.launch { onClipboardSyncActive(true) }
    }

    private suspend fun applyRemoteClipboard(
        payload: ClipboardPayload,
        showToast: Boolean,
        onClipboardPreview: suspend (String, Boolean) -> Unit,
    ) {
        suppressLocalClipboardSyncUntil = Clock.System.now() + 2.seconds

        payload.text?.trim()?.takeIf { it.isNotEmpty() }?.let { trimmed ->
            lastRemoteClipboardReceived = trimmed
            lastLocalClipboardSent = trimmed
            lastRemoteImageHash = null
            lastLocalImageHash = null
            writeClipboardText(trimmed)
            onClipboardPreview(trimmed.take(80), showToast)
            return
        }

        val imageBytes = payload.imageBytes ?: return
        if (imageBytes.isEmpty()) return

        val hash = imageBytes.contentHashCode()
        lastRemoteImageHash = hash
        lastLocalImageHash = hash
        lastRemoteClipboardReceived = null
        lastLocalClipboardSent = null

        val mimeType = payload.imageMimeType ?: "image/png"
        val extension =
            when {
                mimeType.contains("png") -> "png"
                mimeType.contains("gif") -> "gif"
                mimeType.contains("webp") -> "webp"
                else -> "jpg"
            }
        writeClipboardContent(
            ClipboardContent.Image(
                bytes = imageBytes,
                fileName = "clipboard.$extension",
                mimeType = mimeType,
            ),
        )
        onClipboardPreview("Image copied from remote", showToast)
    }

    private fun buildAvailablePresets(streamPreset: ViewportPreset?): List<ViewportPreset> = buildList {
        addAll(ViewportPreset.defaults)
        streamPreset?.let { add(it) }
    }.distinctBy { it.id }

    private fun resolveActivePreset(current: ViewportPreset, streamPreset: ViewportPreset?): ViewportPreset = when {
        current.id == ViewportPreset.Full.id -> current
        current.id == "match_stream" && streamPreset != null -> streamPreset
        else -> current
    }
}
