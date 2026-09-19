package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.file.configureFileTransfer
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.stageRelayHostCert
import com.luminaflex.engine.quality.QualityLock
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.engine.rust.sendTextInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/**
 * Lumina native engine — QUIC or MoQT video via Rust (`connect()` dispatches on agreed transport).
 */
class LuminaProtocolEngine(private val bridge: RustEngineBridge, override val transport: TransportType = TransportType.QUIC) :
    ProtocolEngine {
    override var isConnected: Boolean = false
        private set

    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _fileProgress = MutableSharedFlow<FileTransferProgress>(extraBufferCapacity = 4)
    private val _collabCursors = MutableSharedFlow<CollaboratorCursor>(extraBufferCapacity = 16)
    private val _collabParticipants = MutableSharedFlow<CollaboratorParticipant>(extraBufferCapacity = 8)
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private val _chat = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 16)
    private val connectionGeneration = ConnectionGenerationGuard()

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()

    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = _fileProgress.asSharedFlow()

    override fun observeCollaboratorCursors(): Flow<CollaboratorCursor> = _collabCursors.asSharedFlow()

    override fun observeCollaboratorParticipants(): Flow<CollaboratorParticipant> = _collabParticipants.asSharedFlow()

    override fun observeRemoteAudio(): Flow<AudioFrame> = _remoteAudio.asSharedFlow()

    override fun observeChat(): Flow<ChatMessage> = _chat.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = connectInternal(session, false)

    override suspend fun connectDesktopCompanion(session: NegotiatedSession): Result<Unit> {
        if (transport != TransportType.QUIC || session.relayEndpoint != null) {
            return unsupportedProtocolOperation("Companion mode currently requires direct QUIC")
        }
        return connectInternal(session, true)
    }

    private suspend fun connectInternal(session: NegotiatedSession, companionMode: Boolean): Result<Unit> = runCatching {
        val generation = connectionGeneration.begin()
        isConnected = false
        latestDesktopSnapshot = null
        bridge.configureFileTransfer()
        // The certificate supplied by pairing must be the same certificate the
        // transport verifies, rather than an unrelated default certificate file.
        val hostCertPath = connectionCertificatePath(session.hostCertB64, session.certPath, ::stageRelayHostCert)
        withContext(Dispatchers.IO) {
            bridge.initialize(
                sessionId = session.sessionId,
                relayEndpoint = session.relayEndpoint,
                capabilitiesJson =
                bridge.serializeCapabilities(
                    capability = session.agreed.copy(transport = transport),
                    hostAddress = session.hostAddress,
                    certPath = hostCertPath?.let(::resolveHostCertPath),
                ).let { serialized ->
                    val fields = kotlinx.serialization.json.Json.parseToJsonElement(serialized) as kotlinx.serialization.json.JsonObject
                    kotlinx.serialization.json.JsonObject(fields + ("companion_mode" to kotlinx.serialization.json.JsonPrimitive(companionMode))).toString()
                },
            )
            // Prove knowledge of the shared E2EE credential during the Rust-side
            // handshake; null keeps the ECDHE-only fallback. Must be set before
            // connect() runs the handshake.
            bridge.setSessionCredential(session.e2eeCredential)
            bridge.connect()
        }
        try {
            bridge.startControlPump(
                clipboardTextCallback = { text ->
                    connectionGeneration.publishIfCurrent(generation) {
                        _clipboard.tryEmit(ClipboardPayload(text = text))
                    }
                },
                clipboardImageCallback = { mimeType, data ->
                    connectionGeneration.publishIfCurrent(generation) {
                        _clipboard.tryEmit(ClipboardPayload(imageBytes = data, imageMimeType = mimeType))
                    }
                },
                fileProgressCallback = { id, transferred, total ->
                    connectionGeneration.publishIfCurrent(generation) {
                        _fileProgress.tryEmit(
                            FileTransferProgress(
                                transferId = id,
                                bytesTransferred = transferred,
                                totalBytes = total,
                            ),
                        )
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
                        _collabParticipants.tryEmit(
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
                        _chat.tryEmit(
                            ChatMessage(
                                text = text,
                                fromHost = fromHost,
                                timestampMs = timestampUs / 1_000L,
                            ),
                        )
                    }
                },
            )

            if (!companionMode) bridge.startFramePump { frame ->
                connectionGeneration.publishIfCurrent(generation) {
                    _videoFrames.tryEmit(
                        VideoFrame(
                            width = frame.width,
                            height = frame.height,
                            timestampUs = frame.timestampUs,
                            data = frame.data,
                            stride = frame.stride,
                        ),
                    )
                }
            }
            bridge.startMetricsPump { metrics ->
                connectionGeneration.publishIfCurrent(generation) {
                    _metrics.value =
                        StreamMetrics(
                            latencyMs = metrics.latencyMs,
                            fps = metrics.fps,
                            bitrateKbps = metrics.bitrateKbps,
                            packetLoss = metrics.packetLoss,
                            jitterMs = metrics.jitterMs,
                            deliveredFps = metrics.deliveredFps,
                            decodedFps = metrics.decodedFps,
                            presentedFps = metrics.presentedFps,
                            frameAgeMs = metrics.frameAgeMs,
                            queueDepth = metrics.queueDepth,
                            queueCapacity = metrics.queueCapacity,
                            backpressureMs = metrics.backpressureMs,
                            backpressureEvents = metrics.backpressureEvents,
                        )
                }
            }

            val displays =
                runCatching { bridge.fetchDisplays() }
                    .getOrElse { bridge.getDisplays() }
            connectionGeneration.publishIfCurrent(generation) {
                _displays.value = displays
                // Connected only once every pump has registered.
                isConnected = true
            }
        } catch (cause: Throwable) {
            // A pump failed to register: tear down the half-open session and stay disconnected.
            if (connectionGeneration.isCurrent(generation)) {
                runCatching { disconnect() }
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
        // Retire the token before touching the native bridge. Native callbacks
        // may race with teardown, and must not publish into the next session.
        connectionGeneration.retire()
        bridge.stopAudio()
        bridge.disconnect()
        isConnected = false
        _displays.value = emptyList()
        latestDesktopSnapshot = null
    }

    override suspend fun sendCollaboratorCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean): Result<Unit> =
        runCatching {
            requireConnected("Collaborator cursor")
            bridge.sendCollabCursor(participantId, name, x, y, active)
        }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        requireConnected("Input")
        bridge.sendInput(bridge.serializeInput(event))
    }

    private val companionJson = Json { ignoreUnknownKeys = true }
    private var latestDesktopSnapshot: DesktopCompanionSnapshot? = null

    override suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> =
        invokeDesktopCompanion(DesktopCompanionAction(type = "snapshot"))

    override suspend fun invokeDesktopAction(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> =
        invokeDesktopCompanion(latestDesktopSnapshot?.let(action::scopedTo) ?: action)

    override suspend fun setDesktopVideoEnabled(enabled: Boolean): Result<Unit> = runCatching {
        invokeDesktopAction(DesktopCompanionAction("video", enabled.toString())).getOrThrow()
    }

    private suspend fun invokeDesktopCompanion(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> = runCatching {
        if (transport != TransportType.QUIC) {
            throw UnsupportedProtocolOperation("Desktop companion requires direct QUIC")
        }
        requireConnected("Desktop companion")
        val response = companionJson.decodeFromString<CompanionWireResponse>(
            withContext(Dispatchers.IO) {
                bridge.desktopCompanionRequest(companionJson.encodeToString(action))
            },
        )
        val snapshot = response.requireSupportedSnapshot()
        snapshot.also { latestDesktopSnapshot = it }
    }.onFailure { error ->
        if (error is CancellationException) throw error
    }

    override suspend fun sendTextInput(text: String): Result<Unit> = runCatching {
        requireConnected("Text input")
        bridge.sendTextInput(text)
    }

    override suspend fun sendPasteText(text: String): Result<Unit> = runCatching {
        requireConnected("Paste input")
        bridge.sendInput(bridge.serializeInput(InputEvent.PasteText(text)))
    }

    override suspend fun sendCurtain(enabled: Boolean): Result<Unit> = runCatching {
        requireConnected("Curtain")
        bridge.sendCurtain(enabled)
    }

    override suspend fun sendPowerAction(action: PowerAction): Result<Unit> = runCatching {
        requireConnected("Power action")
        bridge.sendPowerAction(action.wireName)
    }

    override suspend fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String): Result<Unit> =
        runCatching {
            requireConnected("Stream configuration")
            bridge.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
        }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        requireConnected("Clipboard")
        bridge.sendClipboardPayload(
            text = data.text,
            mimeType = data.imageMimeType,
            imageData = data.imageBytes,
        )
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = runCatching {
        requireConnected("File transfer")
        val id =
            withContext(Dispatchers.Default) {
                bridge.startFileTransfer(request.path, request.direction.name)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runCatching {
        requireConnected("Remote directory listing")
        withContext(Dispatchers.Default) {
            bridge.fetchRemoteDirectory(path)
        }
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = runCatching {
        requireConnected("Remote file download")
        val id =
            withContext(Dispatchers.Default) {
                bridge.requestRemoteFileDownload(remotePath)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> = runCatching {
        requireConnected("File upload")
        val id =
            withContext(Dispatchers.Default) {
                bridge.startFileTransferTo(localPath, TransferDirection.UPLOAD.name, remoteDirectory)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        requireConnected("Display selection")
        bridge.selectDisplay(index)
        _displays.value = bridge.getDisplays()
    }

    override suspend fun startAudio(): Result<Unit> = runCatching {
        requireConnected("Audio")
        bridge.startAudio()
    }

    override suspend fun stopAudio(): Result<Unit> = runCatching {
        requireConnected("Audio")
        bridge.stopAudio()
    }

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = runCatching {
        requireConnected("Audio")
        bridge.sendAudio(frame.samples)
    }
}

/**
 * Serializes connection-token checks with event publication so a callback that
 * races disconnect either publishes before retirement or is rejected entirely.
 */
internal class ConnectionGenerationGuard {
    private val lock = QualityLock()
    private var currentGeneration = 0L

    fun begin(): Long = lock.withLock {
        ++currentGeneration
    }

    fun retire(): Long = lock.withLock {
        ++currentGeneration
    }

    fun isCurrent(generation: Long): Boolean = lock.withLock {
        currentGeneration == generation
    }

    fun publishIfCurrent(generation: Long, publish: () -> Unit): Boolean = lock.withLock {
        if (currentGeneration != generation) {
            false
        } else {
            publish()
            true
        }
    }
}

/** Never fall back to another identity when a supplied pairing certificate is invalid. */
internal fun connectionCertificatePath(
    certificate: String?,
    configuredPath: String?,
    stage: (String) -> String?,
): String? = if (certificate != null) {
    requireNotNull(stage(certificate)) { "Could not stage paired host certificate" }
} else configuredPath
