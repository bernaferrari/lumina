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
import com.lumina.engine.protocol.ProtocolOperationFailure
import com.lumina.engine.protocol.ProtocolOperationFailureKind
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.ClipboardContent
import com.lumina.ui.platform.ClipboardImageIdentity
import com.lumina.ui.platform.observeLocalClipboardChanges
import com.lumina.ui.platform.readClipboardContentForTransfer
import com.lumina.ui.platform.writeClipboardContent
import com.lumina.ui.platform.writeClipboardText
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_image_copied_from_remote
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal class SessionEngineObserver(
    private val scope: CoroutineScope,
    private val onFrameCaptured: suspend (Int, Int) -> Unit,
    private val onMetrics: suspend (StreamMetrics) -> Unit,
    private val onHostIdle: suspend (HostIdleObservation) -> Unit,
    private val onFrame: suspend (VideoFrame, List<ViewportPreset>, ViewportPreset, SessionFramePublication.Lease) -> Unit,
    private val onDisplays: suspend (ProtocolEngine, List<com.lumina.domain.model.RemoteDisplay>, () -> Boolean) -> Unit,
    private val onClipboardPreview: suspend (UiText, Boolean) -> Unit,
    private val onFileTransfer: suspend (ProtocolEngine, List<FileTransferProgress>) -> Unit,
    private val onRemoteAudio: suspend (AudioFrame, SessionFramePublication.Lease) -> Unit,
    private val onCollabCursor: suspend (CollaboratorCursor) -> Unit,
    private val onClipboardSyncActive: suspend (Boolean) -> Unit,
    private val onChat: suspend (ChatMessage) -> Unit,
    private val onRemoteCursor: suspend (com.lumina.engine.protocol.RemoteCursor?) -> Unit = {},
    private val onConnectionEvent: suspend (ProtocolEngine, ConnectionEvent) -> Unit,
    private val framePublication: SessionFramePublication = SessionFramePublication(),
    private val clipboardPermitted: () -> Boolean = { true },
    private val clipboardChanges: () -> Flow<ClipboardContent> = {
        observeLocalClipboardChanges(read = { if (clipboardPermitted()) readClipboardContentForTransfer() else null })
    },
    private val writeText: (String) -> Unit = ::writeClipboardText,
    private val writeContent: (ClipboardContent) -> Unit = ::writeClipboardContent,
) {
    private var observationJob: Job? = null
    private var controlObservationJob: Job? = null
    private var observedControlEngine: ProtocolEngine? = null
    private var clipboardSyncJob: Job? = null
    private val clipboardState = SessionFramePublicationLock()
    private var clipboardRevision = 0L
    private var lastLocalClipboardSent: String? = null
    private var lastRemoteClipboardReceived: String? = null
    private var lastLocalImage: ClipboardImageIdentity? = null
    private var lastRemoteImage: ClipboardImageIdentity? = null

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
        val observedGeneration = protocolEngine.sessionGeneration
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
                val cachedPresets = lastPresets
                val presets =
                    if (streamPreset == lastStreamPreset && cachedPresets != null) {
                        cachedPresets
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
                val isCurrent = { frameLease.isCurrent && protocolEngine.sessionGeneration == observedGeneration }
                if (isCurrent()) onDisplays(protocolEngine, displays, isCurrent)
            }
        }
        observationScope.launch {
            // The native host seeds its existing clipboard without forwarding it.
            // Every event here is a received clipboard notification; guessing that
            // the first three seconds are a snapshot loses genuine early copies.
            protocolEngine.observeClipboard().collectLatest { payload ->
                if (!frameLease.isCurrent || !clipboardPermitted()) return@collectLatest
                // Already here: a repeat, or the host echoing what this device just sent.
                val text = payload.text
                if (text != null && clipboardState.withLock { text == lastRemoteClipboardReceived || text == lastLocalClipboardSent }) {
                    return@collectLatest
                }
                applyRemoteClipboard(payload, showToast = true, onClipboardPreview)
            }
        }
        startLocalClipboardSync(protocolEngine, observationScope, frameLease)
        observationScope.launch {
            protocolEngine.observeCollaboratorCursors().collectLatest { cursor ->
                onCollabCursor(cursor)
            }
        }
        observationScope.launch {
            protocolEngine.observeRemoteAudio().collectLatest { frame ->
                if (frameLease.isCurrent) onRemoteAudio(frame, frameLease)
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
        clipboardState.withLock {
            clipboardRevision++
            lastLocalClipboardSent = null
            lastRemoteClipboardReceived = null
            lastLocalImage = null
            lastRemoteImage = null
        }
    }

    /** True when no engine observation is currently attached. Test-visible on purpose. */
    fun hasNoActiveObservation(): Boolean = observationJob == null && controlObservationJob == null

    private fun startLocalClipboardSync(
        protocolEngine: ProtocolEngine,
        observationScope: CoroutineScope,
        lease: SessionFramePublication.Lease,
    ) {
        clipboardSyncJob?.cancel()
        clipboardSyncJob =
            observationScope.launch {
                clipboardChanges().collectLatest { content ->
                    if (!lease.isCurrent || !clipboardPermitted()) return@collectLatest
                    when (content) {
                        is ClipboardContent.Text -> {
                            val text = content.value
                            if (text.isEmpty()) return@collectLatest
                            if (clipboardState.withLock { text == lastRemoteClipboardReceived || text == lastLocalClipboardSent }) {
                                return@collectLatest
                            }
                            sendClipboardWithRetry(protocolEngine, lease, ClipboardPayload(text = text)) {
                                lastLocalClipboardSent = text
                                lastRemoteClipboardReceived = null
                                lastLocalImage = null
                                lastRemoteImage = null
                            }
                        }
                        is ClipboardContent.Image -> {
                            if (clipboardState.withLock {
                                    lastRemoteImage?.matches(content.bytes, content.mimeType) == true ||
                                        lastLocalImage?.matches(content.bytes, content.mimeType) == true
                                }
                            ) {
                                return@collectLatest
                            }
                            sendClipboardWithRetry(
                                protocolEngine,
                                lease,
                                ClipboardPayload(imageBytes = content.bytes, imageMimeType = content.mimeType),
                            ) {
                                lastLocalImage = ClipboardImageIdentity(content.bytes, content.mimeType)
                                lastRemoteImage = null
                                lastLocalClipboardSent = null
                                lastRemoteClipboardReceived = null
                            }
                        }
                    }
                }
            }
        observationScope.launch { if (lease.isCurrent) onClipboardSyncActive(clipboardPermitted()) }
    }

    /** collectLatest cancels an older copy when new local content arrives. */
    private suspend fun sendClipboardWithRetry(
        engine: ProtocolEngine,
        lease: SessionFramePublication.Lease,
        payload: ClipboardPayload,
        onAdmitted: () -> Unit,
    ) {
        val revision = clipboardState.withLock { clipboardRevision }
        var waitMs = 100L
        while (lease.isCurrent && clipboardPermitted() && clipboardState.withLock { clipboardRevision == revision }) {
            val result = try {
                engine.sendClipboard(payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            if (result.isSuccess) {
                clipboardState.withLock {
                    if (lease.isCurrent && clipboardPermitted() && clipboardRevision == revision) onAdmitted()
                }
                return
            }
            val kind = (error as? ProtocolOperationFailure)?.kind
            if (kind == ProtocolOperationFailureKind.UNSUPPORTED ||
                kind == ProtocolOperationFailureKind.DENIED ||
                error is UnsupportedOperationException ||
                error?.isPlatformSecurityDenial() == true ||
                error is IllegalArgumentException
            ) {
                return
            }
            delay(waitMs)
            waitMs = (waitMs * 2).coerceAtMost(2_000L)
        }
    }

    private suspend fun applyRemoteClipboard(
        payload: ClipboardPayload,
        showToast: Boolean,
        onClipboardPreview: suspend (UiText, Boolean) -> Unit,
    ) {
        payload.text?.takeIf { it.isNotEmpty() }?.let { text ->
            clipboardState.withLock {
                clipboardRevision++
                lastRemoteClipboardReceived = text
                lastLocalClipboardSent = text
                lastRemoteImage = null
                lastLocalImage = null
            }
            writeText(text)
            onClipboardPreview(verbatim(text.take(80)), showToast)
            return
        }

        val imageBytes = payload.imageBytes ?: return
        if (imageBytes.isEmpty()) return

        val mimeType = payload.imageMimeType ?: "image/png"
        val alreadyHere = clipboardState.withLock {
            lastRemoteImage?.matches(imageBytes, mimeType) == true || lastLocalImage?.matches(imageBytes, mimeType) == true
        }
        if (alreadyHere) return
        val identity = ClipboardImageIdentity(imageBytes, mimeType)
        clipboardState.withLock {
            clipboardRevision++
            lastRemoteImage = identity
            lastLocalImage = identity
            lastRemoteClipboardReceived = null
            lastLocalClipboardSent = null
        }

        val extension =
            when {
                mimeType.contains("png") -> "png"
                mimeType.contains("gif") -> "gif"
                mimeType.contains("webp") -> "webp"
                else -> "jpg"
            }
        writeContent(
            ClipboardContent.Image(
                bytes = imageBytes,
                fileName = "clipboard.$extension",
                mimeType = mimeType,
            ),
        )
        onClipboardPreview(uiText(Res.string.msg_image_copied_from_remote), showToast)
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
