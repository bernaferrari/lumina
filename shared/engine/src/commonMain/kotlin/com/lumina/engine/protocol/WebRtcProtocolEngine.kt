package com.lumina.engine.protocol

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.engine.platform.stageRelayHostCert
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.rust.sendTextInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** WebRTC data-channel fallback — Rust [lumina-transport::webrtc] + relay signaling. */
class WebRtcProtocolEngine internal constructor(private val bridge: RustEngineBridge, private val nativeSession: WebRtcSessionBackend) :
    ProtocolEngine {
    constructor(bridge: RustEngineBridge) : this(bridge, BridgeWebRtcSessionBackend(bridge))

    override val transport: TransportType = TransportType.WEBRTC
    override var isConnected: Boolean = false
        private set

    override var cursorPresentation: CursorPresentation = CursorPresentation.Unspecified
        private set

    private val streams = RustStreamChannels()
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
    private val fileTransfers = FileTransferSnapshots("native")
    private val _collabCursors = MutableSharedFlow<CollaboratorCursor>(extraBufferCapacity = 16)
    private val _collabParticipants = MutableSharedFlow<CollaboratorParticipant>(extraBufferCapacity = 64)
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private val _chat = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 64)
    private val connectionGeneration = ConnectionGenerationGuard()
    private val connectionScope = OwnedConnectionScope()
    private val connectionLossMonitor = NativeConnectionLossMonitor(
        generations = connectionGeneration,
        readIsConnected = nativeSession::isConnected,
        onRetired = {
            // Retirement invalidates callbacks; normal teardown still owns the open native session.
            fileTransfers.interruptActive()
            isConnected = false
            cursorPresentation = CursorPresentation.Unspecified
            streams.clearVideoFrames()
            _displays.value = emptyList()
            streams.metrics.value = StreamMetrics()
        },
    )

    /**
     * True between a successful [bridge.webrtcConnect] and the matching teardown in [disconnect].
     * Distinct from [isConnected] so a half-open session (connect succeeded, pump registration
     * failed) is still torn down while [disconnect] stays idempotent for callers.
     */
    private var nativeSessionOpen = false
    private var pairingAuthority = PairingAuthorityKind.NATIVE_CERTIFICATE

    override fun setAppForeground(foreground: Boolean) = connectionLossMonitor.setAppForeground(foreground)

    override fun observeConnectionEvents(): Flow<ConnectionEvent> = connectionLossMonitor.events

    override fun observeVideoFrames(): Flow<VideoFrame> = streams.videoFrames.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = streams.metrics.asStateFlow()

    override fun observeHostIdle(): Flow<HostIdleObservation> = streams.idleObservations.asSharedFlow()

    /** Connection token heartbeat events are stamped with; see [ConnectionGenerationGuard]. */
    override val sessionGeneration: Long get() = connectionGeneration.current()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    override fun observeClipboard(): Flow<ClipboardPayload> = streams.clipboard.asSharedFlow()

    override fun observeFileTransfers(): Flow<List<FileTransferProgress>> = fileTransfers.snapshots

    override fun observeCollaboratorCursors(): Flow<CollaboratorCursor> = _collabCursors.asSharedFlow()

    override fun observeCollaboratorParticipants(): Flow<CollaboratorParticipant> = _collabParticipants.asSharedFlow()

    override fun observeRemoteAudio(): Flow<AudioFrame> = _remoteAudio.asSharedFlow()

    override fun observeChat(): Flow<ChatMessage> = _chat.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runSuspendCatching {
        cursorPresentation = CursorPresentation.Unspecified
        if (session.pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN) {
            require(
                session.role == SessionRole.VIEWER &&
                    session.agreed.transport == TransportType.WEBRTC &&
                    session.agreed.e2ee &&
                    !session.agreed.bidirectionalAudio &&
                    !session.agreed.bidirectionalVideo &&
                    !session.agreed.fileTransfer &&
                    !session.agreed.clipboardFiles &&
                    !session.agreed.collaboration &&
                    !session.agreed.recording &&
                    !session.agreed.printing &&
                    !session.e2eeCredential.isNullOrBlank() &&
                    session.e2eeCredential != session.relayToken &&
                    session.certPath == null &&
                    session.hostCertB64 == null &&
                    session.hostAddress == null,
            ) {
                "Browser screen sessions require independent view-only authority"
            }
        }
        pairingAuthority = session.pairingAuthority
        val generation = connectionGeneration.begin()
        connectionLossMonitor.stop()
        val attemptScope = connectionScope.renew()
        isConnected = false
        session.relayEndpoint ?: error("WebRTC requires a relay signaling endpoint")
        val certPath = if (session.pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN) {
            ""
        } else {
            session.hostCertB64?.let(::stageRelayHostCert)?.let(::resolveHostCertPath)
                ?: session.certPath?.let(::resolveHostCertPath)
                ?: resolveHostCertPath("host-cert.der")
        }
        // Own and validate the runtime before installing credentials or
        // negotiating. Each factory viewer has a private bridge/handle.
        nativeSession.initialize(session, certPath)
        nativeSessionOpen = true
        try {
            nativeSession.connect(session, certPath)
            nativeSession.startFramePump(
                frameCallback = { frame ->
                    connectionGeneration.publishIfCurrent(generation) { streams.emitFrame(frame) }
                },
                metricsCallback = { metrics ->
                    connectionGeneration.publishIfCurrent(generation) { streams.emitMetrics(metrics, generation) }
                },
            )
            nativeSession.startControlPump(
                clipboardTextCallback = { text ->
                    connectionGeneration.publishIfCurrent(generation) { streams.emitClipboardText(text) }
                },
                clipboardImageCallback = { mimeType, data ->
                    connectionGeneration.publishIfCurrent(generation) { streams.emitClipboardImage(mimeType, data) }
                },
                fileProgressCallback = { transfers ->
                    connectionGeneration.publishIfCurrent(generation) {
                        fileTransfers.publishAll(transfers)
                    }
                },
                collabCursorCallback = { id, name, x, y, active ->
                    connectionGeneration.publishIfCurrent(generation) {
                        _collabCursors.tryEmit(
                            CollaboratorCursor(
                                participantId = id,
                                name = name,
                                x = x,
                                y = y,
                                active = active,
                            ),
                        )
                    }
                },
                collabParticipantCallback = { id, name, joined ->
                    connectionGeneration.publishIfCurrent(generation) {
                        emitCollabParticipant(
                            CollaboratorParticipant(
                                participantId = id,
                                name = name,
                                joined = joined,
                            ),
                        )
                    }
                },
                audioCallback = { timestampUs, sampleRate, channels, samples ->
                    connectionGeneration.publishIfCurrent(generation) {
                        _remoteAudio.tryEmit(
                            AudioFrame(
                                samples = samples,
                                sampleRate = sampleRate,
                                channels = channels,
                                timestampUs = timestampUs,
                            ),
                        )
                    }
                },
                chatCallback = { text, fromHost, timestampUs ->
                    connectionGeneration.publishIfCurrent(generation) {
                        emitChat(
                            ChatMessage(
                                text = text,
                                fromHost = fromHost,
                                timestampMs = timestampUs / 1_000L,
                            ),
                        )
                    }
                },
            )

            // Browser owners share one captured surface and cannot answer the
            // native display-list RPC. Video frames supply its actual size.
            val displays = if (session.pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN) {
                emptyList()
            } else {
                runCatching { nativeSession.fetchDisplays() }.getOrElse { nativeSession.getDisplays() }
            }
            val presentation = if (session.pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN) {
                CursorPresentation.Unspecified
            } else {
                try {
                    nativeSession.cursorPresentation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    CursorPresentation.Unspecified
                }
            }
            connectionGeneration.publishIfCurrent(generation) {
                cursorPresentation = presentation
                _displays.value = displays
                // Connected only once every pump has registered.
                isConnected = true
                connectionLossMonitor.start(generation, attemptScope)
            }
        } catch (cause: Throwable) {
            // A pump failed to register: tear down the half-open session and stay disconnected.
            if (connectionGeneration.isCurrent(generation)) {
                runSuspendCatching { disconnect() }
            }
            throw cause
        }
        Unit
    }.onFailure { error ->
        // Closing the screen cancels its coroutine; never turn that cancellation
        // into a connection failure that triggers automatic retry.
        if (error is CancellationException) throw error
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        noteFramePresented(null)
        cursorPresentation = CursorPresentation.Unspecified
        // Retire even a disconnected/half-open owner before cancelling its monitor.
        connectionGeneration.retire()
        connectionLossMonitor.stop()
        connectionScope.cancel()
        fileTransfers.interruptActive()
        if (!isConnected && !nativeSessionOpen) return@runCatching
        // Observable state is cleared FIRST so racing callbacks observe a
        // disconnected engine while the native teardown below runs.
        isConnected = false
        _displays.value = emptyList()
        runCatching { nativeSession.stopAudio() }
            .onFailure { println("WARN [WebRtcProtocolEngine] stopAudio failed during disconnect: ${it.message}") }
        try {
            nativeSession.disconnectWebRtc()
        } finally {
            try {
                nativeSession.close()
            } finally {
                nativeSessionOpen = false
            }
        }
    }

    private fun emitCollabParticipant(participant: CollaboratorParticipant) {
        if (!_collabParticipants.tryEmit(participant)) {
            println("WARN [WebRtcProtocolEngine] Dropped collaborator participant event for ${participant.participantId}")
        }
    }

    private fun emitChat(message: ChatMessage) {
        if (!_chat.tryEmit(message)) {
            println("WARN [WebRtcProtocolEngine] Dropped chat message event")
        }
    }

    private fun requireRemoteControl(operation: String) {
        requireConnected(operation)
        if (pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN) {
            throw UnsupportedProtocolOperation("$operation is unavailable for a view-only browser screen")
        }
    }

    override suspend fun sendCollaboratorCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean): Result<Unit> =
        runCatching {
            requireRemoteControl("Collaborator cursor")
            bridge.sendCollabCursor(participantId, name, x, y, active)
        }

    private val features = NativeSessionFeatures(
        backend = BridgeNativeSessionFeatureBackend(bridge),
        generation = { sessionGeneration },
        connected = { isConnected },
        checkPermission = { operation -> requireRemoteControl(operation) },
    )

    override val scrollDirectionHandledByHost: Boolean get() = true
    override suspend fun sendChat(text: String): Result<Unit> = features.execute("Chat") { sendChat(text) }
    override suspend fun captureScreenshot(): Result<VideoFrame> = features.execute("Screenshot") { captureScreenshot() }
    override suspend fun sendWhiteboard(pathsJson: String): Result<Unit> = features.execute("Shared drawing") { sendWhiteboard(pathsJson) }
    override suspend fun requestSwitchSides(): Result<Unit> = unsupportedProtocolOperation("The peer has not advertised switching sides")
    override suspend fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?): Result<Unit> =
        unsupportedProtocolOperation("The peer has not advertised session transfer")
    override suspend fun startVpnTunnel(configJson: String): Result<Unit> = features.execute("VPN") { startVpnTunnel(configJson) }
    override suspend fun stopVpnTunnel(): Result<Unit> = features.execute("VPN") { stopVpnTunnel() }
    override suspend fun openTcpTunnel(localPort: Int): Result<String> = features.execute("Tunnel") { openTcpTunnel(localPort) }
    override suspend fun closeTcpTunnel(tunnelId: String): Result<Unit> = features.execute("Tunnel") { closeTcpTunnel(tunnelId) }
    override suspend fun listTcpTunnels(): Result<List<String>> = features.execute("Tunnels") { listTcpTunnels() }

    private val presentedFrameUs = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)

    override fun noteFramePresented(timestampUs: Long?) {
        presentedFrameUs.value = timestampUs?.takeIf { it > 0L }
    }

    override val presentedFrameTimestampUs: Long? get() = presentedFrameUs.value

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> =
        sendInputEventForFrame(event, presentedFrameTimestampUs)

    override suspend fun sendInputEventForFrame(event: InputEvent, timestampUs: Long?): Result<Unit> = runCatching {
        requireRemoteControl("Input")
        bridge.sendInput(attachPresentedFrame(bridge.serializeInput(event), timestampUs))
    }

    override suspend fun sendTextInput(text: String): Result<Unit> = runCatching {
        requireRemoteControl("Text input")
        bridge.sendTextInput(text)
    }

    override suspend fun sendPasteText(text: String): Result<Unit> = runCatching {
        requireRemoteControl("Paste input")
        bridge.sendInput(attachPresentedFrame(bridge.serializeInput(InputEvent.PasteText(text)), presentedFrameUs.value))
    }

    override suspend fun setReverseScroll(enabled: Boolean): Result<Unit> = runSuspendCatching {
        requireRemoteControl("Scroll direction")
        bridge.setReverseScroll(enabled)
    }

    override suspend fun sendPowerAction(action: PowerAction): Result<Unit> = runCatching {
        requireRemoteControl("Power action")
        bridge.sendPowerAction(action.wireName)
    }

    override suspend fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String): Result<Unit> =
        runCatching {
            requireRemoteControl("Stream configuration")
            bridge.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
        }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        requireRemoteControl("Clipboard")
        bridge.sendClipboardPayload(
            text = data.text,
            mimeType = data.imageMimeType,
            imageData = data.imageBytes,
        )
    }

    override suspend fun cancelFileTransfer(transferId: String): Result<Unit> = runSuspendCatching {
        withContext(Dispatchers.IO) { bridge.cancelFileTransfer(transferId) }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> {
        val generation = connectionGeneration.current()
        return nativeFileTransferAdmission(
            checkAdmission = {
                requireRemoteControl("File transfer")
                check(connectionGeneration.isCurrent(generation)) { "The session connection changed. Try again." }
            },
            admit = { bridge.startFileTransfer(request.path, request.direction.name) },
            cancel = bridge::cancelFileTransfer,
            prepare = {
                if (request.direction ==
                    TransferDirection.DOWNLOAD
                ) {
                    com.lumina.engine.files.LocalReceivedFiles.recover().getOrThrow()
                }
            },
        )
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runSuspendCatching {
        requireRemoteControl("Remote directory listing")
        withContext(Dispatchers.IO) { bridge.fetchRemoteDirectory(path) }
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> {
        val generation = connectionGeneration.current()
        return nativeFileTransferAdmission(
            checkAdmission = {
                requireRemoteControl("Remote file download")
                check(connectionGeneration.isCurrent(generation)) { "The session connection changed. Try again." }
            },
            admit = { bridge.requestRemoteFileDownload(remotePath) },
            cancel = bridge::cancelFileTransfer,
            prepare = { com.lumina.engine.files.LocalReceivedFiles.recover().getOrThrow() },
        )
    }

    override suspend fun downloadRemoteFolder(remotePath: String): Result<FileTransferHandle> = nativeFileTransferAdmission(
        checkAdmission = { requireRemoteControl("Folder download") },
        admit = { bridge.requestRemoteFolderDownload(remotePath, com.lumina.engine.platform.resolveFolderReceiveCache()) },
        cancel = bridge::cancelFileTransfer,
    )

    override suspend fun uploadFolderToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        nativeFileTransferAdmission(
            checkAdmission = { requireRemoteControl("Folder upload") },
            admit = { bridge.uploadFolder(localPath, remoteDirectory) },
            cancel = bridge::cancelFileTransfer,
        )

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        nativeFileTransferAdmission(
            checkAdmission = { requireRemoteControl("File upload") },
            admit = { bridge.startFileTransferTo(localPath, TransferDirection.UPLOAD.name, remoteDirectory) },
            cancel = bridge::cancelFileTransfer,
        )

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        requireRemoteControl("Display selection")
        bridge.selectDisplay(index)
        _displays.value = bridge.getDisplays()
    }

    override suspend fun selectDisplay(display: RemoteDisplay): Result<DisplaySelectionOutcome> {
        val generation = sessionGeneration
        return selectNativeDisplay(presentedFrameUs, { isConnected && sessionGeneration == generation }) {
            requireRemoteControl("Display selection")
            bridge.selectDisplayConfirmed(display.index, display.name)
        }
    }

    override suspend fun startAudio(): Result<Unit> = runCatching {
        requireRemoteControl("Audio")
        bridge.startAudio()
    }

    override suspend fun stopAudio(): Result<Unit> = runCatching {
        requireRemoteControl("Audio")
        bridge.stopAudio()
    }

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = runCatching {
        requireRemoteControl("Audio")
        bridge.sendAudio(frame.samples)
    }
}

/** [runCatching] for suspend blocks: cancellation propagates instead of becoming a failure. */
private suspend fun <R> runSuspendCatching(block: suspend () -> R): Result<R> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

fun RustEngineBridge.sendWebrtcTextInput(text: String) {
    webrtcSendInput(serializeInput(InputEvent.Text(text)))
}
