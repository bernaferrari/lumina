package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.file.configureFileTransfer
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.engine.rust.sendTextInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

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

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()

    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = _fileProgress.asSharedFlow()

    override fun observeCollaboratorCursors(): Flow<CollaboratorCursor> = _collabCursors.asSharedFlow()

    override fun observeCollaboratorParticipants(): Flow<CollaboratorParticipant> = _collabParticipants.asSharedFlow()

    override fun observeRemoteAudio(): Flow<AudioFrame> = _remoteAudio.asSharedFlow()

    override fun observeChat(): Flow<ChatMessage> = _chat.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        bridge.configureFileTransfer()
        bridge.initialize(
            sessionId = session.sessionId,
            relayEndpoint = session.relayEndpoint,
            capabilitiesJson =
            bridge.serializeCapabilities(
                capability = session.agreed.copy(transport = transport),
                hostAddress = session.hostAddress,
                certPath = session.certPath?.let(::resolveHostCertPath),
            ),
        )
        // Prove knowledge of the shared E2EE credential during the Rust-side
        // handshake; null keeps the ECDHE-only fallback. Must be set before
        // connect() runs the handshake.
        bridge.setSessionCredential(session.e2eeCredential)
        bridge.connect()
        try {
            bridge.startControlPump(
                clipboardTextCallback = { text -> _clipboard.tryEmit(ClipboardPayload(text = text)) },
                clipboardImageCallback = { mimeType, data ->
                    _clipboard.tryEmit(ClipboardPayload(imageBytes = data, imageMimeType = mimeType))
                },
                fileProgressCallback = { id, transferred, total ->
                    _fileProgress.tryEmit(
                        FileTransferProgress(
                            transferId = id,
                            bytesTransferred = transferred,
                            totalBytes = total,
                        ),
                    )
                },
                collabCursorCallback = { id, name, x, y, active ->
                    _collabCursors.tryEmit(
                        CollaboratorCursor(
                            participantId = id,
                            name = name,
                            x = x,
                            y = y,
                            active = active,
                        ),
                    )
                },
                collabParticipantCallback = { id, name, joined ->
                    _collabParticipants.tryEmit(
                        CollaboratorParticipant(
                            participantId = id,
                            name = name,
                            joined = joined,
                        ),
                    )
                },
                audioCallback = { timestampUs, sampleRate, channels, samples ->
                    _remoteAudio.tryEmit(
                        AudioFrame(
                            samples = samples,
                            sampleRate = sampleRate,
                            channels = channels,
                            timestampUs = timestampUs,
                        ),
                    )
                },
                chatCallback = { text, fromHost, timestampUs ->
                    _chat.tryEmit(
                        ChatMessage(
                            text = text,
                            fromHost = fromHost,
                            timestampMs = timestampUs / 1_000L,
                        ),
                    )
                },
            )

            bridge.startFramePump { frame ->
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
            bridge.startMetricsPump { metrics ->
                _metrics.value =
                    StreamMetrics(
                        latencyMs = metrics.latencyMs,
                        fps = metrics.fps,
                        bitrateKbps = metrics.bitrateKbps,
                        packetLoss = metrics.packetLoss,
                        jitterMs = metrics.jitterMs,
                    )
            }

            val displays =
                runCatching { bridge.fetchDisplays() }
                    .getOrElse { bridge.getDisplays() }
            _displays.value = displays
            // Connected only once every pump has registered.
            isConnected = true
        } catch (cause: Throwable) {
            // A pump failed to register: tear down the half-open session and stay disconnected.
            runCatching { disconnect() }
            isConnected = false
            throw cause
        }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        bridge.stopAudio()
        bridge.disconnect()
        isConnected = false
        _displays.value = emptyList()
    }

    override suspend fun sendCollaboratorCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean): Result<Unit> =
        runCatching {
            bridge.sendCollabCursor(participantId, name, x, y, active)
        }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        bridge.sendInput(bridge.serializeInput(event))
    }

    override suspend fun sendTextInput(text: String): Result<Unit> = runCatching {
        bridge.sendTextInput(text)
    }

    override suspend fun sendPasteText(text: String): Result<Unit> = runCatching {
        bridge.sendInput(bridge.serializeInput(InputEvent.PasteText(text)))
    }

    override suspend fun sendCurtain(enabled: Boolean): Result<Unit> = runCatching {
        bridge.sendCurtain(enabled)
    }

    override suspend fun sendPowerAction(action: PowerAction): Result<Unit> = runCatching {
        bridge.sendPowerAction(action.wireName)
    }

    override suspend fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String): Result<Unit> =
        runCatching {
            bridge.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
        }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        bridge.sendClipboardPayload(
            text = data.text,
            mimeType = data.imageMimeType,
            imageData = data.imageBytes,
        )
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = runCatching {
        val id =
            withContext(Dispatchers.Default) {
                bridge.startFileTransfer(request.path, request.direction.name)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runCatching {
        withContext(Dispatchers.Default) {
            bridge.fetchRemoteDirectory(path)
        }
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = runCatching {
        val id =
            withContext(Dispatchers.Default) {
                bridge.requestRemoteFileDownload(remotePath)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> = runCatching {
        val id =
            withContext(Dispatchers.Default) {
                bridge.startFileTransferTo(localPath, TransferDirection.UPLOAD.name, remoteDirectory)
            }
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        bridge.selectDisplay(index)
        _displays.value = bridge.getDisplays()
    }

    override suspend fun startAudio(): Result<Unit> = runCatching { bridge.startAudio() }

    override suspend fun stopAudio(): Result<Unit> = runCatching { bridge.stopAudio() }

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = runCatching { bridge.sendAudio(frame.samples) }
}
