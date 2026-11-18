package com.lumina.engine.protocol

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.file.configureFileTransfer
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.engine.platform.stageRelayHostCert
import com.lumina.engine.platform.thisDeviceName
import com.lumina.engine.quality.QualityLock
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.rust.sendTextInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Lumina native engine — QUIC or MoQT video via Rust (`connect()` dispatches on agreed transport).
 */
class LuminaProtocolEngine(private val bridge: RustEngineBridge, override val transport: TransportType = TransportType.QUIC) :
    ProtocolEngine {
    /**
     * Connection flags, control lease, companion assets and the connection's
     * owned background scope. Written by the connect path, native pump
     * callbacks and the loss monitor on different threads, so every access is
     * locked and the lease/scope are released exactly once.
     */
    private val connection = NativeConnectionState<NativeControlLease, CompanionAssetResolver>(NativeControlLease::close)

    override val isConnected: Boolean get() = connection.isConnected

    override val connectedEndpoint: String? get() = connection.connectedEndpoint

    private val streams = RustStreamChannels()
    private val _remoteCursor = MutableStateFlow<RemoteCursor?>(null)
    override fun observeRemoteCursor(): Flow<RemoteCursor?> = _remoteCursor.asStateFlow()
    override var cursorPresentation: CursorPresentation = CursorPresentation.Unspecified
        private set

    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
    private val fileTransfers = FileTransferSnapshots("native")
    private val _collabCursors = MutableSharedFlow<CollaboratorCursor>(extraBufferCapacity = 16)
    private val _collabParticipants = MutableSharedFlow<CollaboratorParticipant>(extraBufferCapacity = 64)
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private val _chat = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 64)
    private val connectionGeneration = ConnectionGenerationGuard()
    private val connectionLossMonitor = NativeConnectionLossMonitor(
        generations = connectionGeneration,
        readIsConnected = { withContext(Dispatchers.IO) { bridge.connectedEndpoint() != null } },
        onRetired = {
            // The guard has already retired native callbacks atomically. The native session
            // stays open until normal disconnect completes native teardown; this callback
            // performs no I/O. Retiring hands the lease and scope out exactly once.
            fileTransfers.interruptActive()
            val released = connection.retire()
            streams.clearVideoFrames()
            _remoteCursor.value = null
            cursorPresentation = CursorPresentation.Unspecified
            _displays.value = emptyList()
            streams.metrics.value = StreamMetrics()
            released.release()
        },
    )

    override fun setAppForeground(foreground: Boolean) {
        connectionLossMonitor.setAppForeground(foreground)
    }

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

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = connectInternal(session, false)

    override suspend fun connectDesktopCompanion(session: NegotiatedSession): Result<Unit> {
        if (transport != TransportType.QUIC || session.relayEndpoint != null) {
            return unsupportedProtocolOperation("Companion mode currently requires direct QUIC")
        }
        return connectInternal(session, true)
    }

    private suspend fun connectInternal(session: NegotiatedSession, companionMode: Boolean): Result<Unit> = runCatching {
        connection.clearConnected()
        _remoteCursor.value = null
        cursorPresentation = CursorPresentation.Unspecified
        val generation = connectionGeneration.begin()
        connectionLossMonitor.stop()
        streams.clearVideoFrames()
        // Background work for this attempt (loss monitor, device-name announcement)
        // lives here and is cancelled on disconnect or retirement.
        val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controlLease = NativeControlLease(
            isCurrent = { isConnected && connectionGeneration.isCurrent(generation) },
            request = { action ->
                val response = companionJson.decodeFromString<CompanionWireResponse>(
                    withContext(Dispatchers.IO) {
                        if (!connectionGeneration.isCurrent(generation)) {
                            throw UnavailableProtocolOperation("The session connection is unavailable.")
                        }
                        bridge.desktopCompanionRequest(companionJson.encodeToString(action))
                    },
                )
                response.requireAppliedSessionChange("control request")
            },
            onFirstControl = {
                if (!companionMode && transport != TransportType.QUIC) {
                    val caps = session.agreed
                    bridge.sendStreamConfig(
                        caps.maxResolution.width,
                        caps.maxResolution.height,
                        caps.targetBitrateKbps,
                        caps.maxFps,
                        caps.colorSpace.name,
                    )
                }
            },
        )
        desktopSnapshotCache.reset(generation)
        val companionAssets = CompanionAssetResolver({ isConnected && connectionGeneration.isCurrent(generation) }) { hashes ->
            val response = companionJson.decodeFromString<CompanionWireResponse>(
                withContext(Dispatchers.IO) {
                    if (!isConnected || !connectionGeneration.isCurrent(generation)) {
                        throw UnavailableProtocolOperation("The session connection is unavailable.")
                    }
                    bridge.desktopCompanionRequest(
                        companionJson.encodeToString(
                            DesktopCompanionAction("assets", companionJson.encodeToString(hashes)),
                        ),
                    )
                },
            )
            response.requireAssetBatch()
        }
        connection.begin(controlLease, companionAssets, connectionScope).release()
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
                    kotlinx.serialization.json.JsonObject(
                        fields + buildMap {
                            put("companion_mode", kotlinx.serialization.json.JsonPrimitive(companionMode))
                            if (transport == TransportType.QUIC && !session.hostCertB64.isNullOrBlank()) {
                                put(
                                    "host_candidates",
                                    kotlinx.serialization.json.JsonArray(
                                        session.hostAddressCandidates
                                            .distinct().take(4).map {
                                                kotlinx.serialization.json.JsonPrimitive(it)
                                            },
                                    ),
                                )
                            }
                        },
                    ).toString()
                },
            )
            // Prove knowledge of the shared E2EE credential during the Rust-side
            // handshake; null keeps the ECDHE-only fallback. Must be set before
            // connect() runs the handshake.
            bridge.setSessionCredential(session.e2eeCredential)
            bridge.connect()
        }
        connection.markNativeOpen()
        try {
            val actualEndpoint = withContext(Dispatchers.IO) { bridge.connectedEndpoint() }
            // Native video workers capture their callback when they start.
            // Register metrics before receiving begins, including the first
            // control-only idle heartbeat, for this connection's generation.
            bridge.startMetricsPump { metrics ->
                connectionGeneration.publishIfCurrent(generation) {
                    streams.emitMetrics(metrics, generation)
                }
            }
            bridge.startCursorPump { cursor ->
                connectionGeneration.publishIfCurrent(generation) {
                    _remoteCursor.value = mergeRemoteCursor(_remoteCursor.value, cursor)
                }
            }
            bridge.startControlPump(
                clipboardTextCallback = { text ->
                    connectionGeneration.publishIfCurrent(generation) {
                        streams.emitClipboardText(text)
                    }
                },
                clipboardImageCallback = { mimeType, data ->
                    connectionGeneration.publishIfCurrent(generation) {
                        streams.emitClipboardImage(mimeType, data)
                    }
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

            if (!companionMode) {
                bridge.startFramePump { frame ->
                    connectionGeneration.publishIfCurrent(generation) {
                        streams.emitFrame(frame)
                    }
                }
            }
            if (!companionMode && transport == TransportType.QUIC) {
                val presentation = try {
                    withContext(Dispatchers.IO) {
                        queryCursorPresentation(bridge::desktopCompanionRequest)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    CursorPresentation.Unspecified
                }
                connectionGeneration.publishIfCurrent(generation) {
                    cursorPresentation = presentation
                }
            }
            val displays =
                runCatching { bridge.fetchDisplays() }
                    .getOrElse { bridge.getDisplays() }
            connectionGeneration.publishIfCurrent(generation) {
                _displays.value = displays
                // Connected only once every pump has registered.
                connection.publishConnected(actualEndpoint)
                if (transport == TransportType.QUIC) connectionLossMonitor.start(generation, connectionScope)
            }
            // Tell the computer what this device is called, so its paired-devices list says
            // "Galaxy S25" rather than "Paired device". Hosts that predate it ignore the action.
            if (transport == TransportType.QUIC) {
                connectionScope.launch(Dispatchers.IO) {
                    runCatching {
                        if (!connectionGeneration.isCurrent(generation)) return@runCatching
                        bridge.desktopCompanionRequest(
                            kotlinx.serialization.json.buildJsonObject {
                                put("type", kotlinx.serialization.json.JsonPrimitive("viewer_name"))
                                put("target", kotlinx.serialization.json.JsonPrimitive(thisDeviceName().take(64)))
                            }.toString(),
                        )
                    }
                }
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
        noteFramePresented(null)
        fileTransfers.interruptActive()
        // Retire before monitor cancellation/feedback reset: a racing terminal observation
        // either publishes before this retirement or is rejected without refilling feedback.
        connectionGeneration.retire()
        connectionLossMonitor.stop()
        // Observable state is cleared FIRST so racing callbacks observe a
        // disconnected engine while the native teardown below runs. The lease
        // and connection scope leave the state exactly once, even when a loss
        // retirement races this disconnect.
        val teardown = connection.beginDisconnect()
        teardown.released.release()
        if (!teardown.nativeTeardown) return@runCatching
        streams.clearVideoFrames()
        _remoteCursor.value = null
        cursorPresentation = CursorPresentation.Unspecified
        _displays.value = emptyList()
        streams.metrics.value = StreamMetrics()
        desktopSnapshotCache.reset(connectionGeneration.current())
        runCatching { bridge.stopAudio() }
            .onFailure { println("WARN [LuminaProtocolEngine] stopAudio failed during disconnect: ${it.message}") }
        runCatching { bridge.disconnect() }
            .onFailure { println("WARN [LuminaProtocolEngine] disconnect failed during disconnect: ${it.message}") }
        connection.finishDisconnect()
    }

    private fun emitCollabParticipant(participant: CollaboratorParticipant) {
        if (!_collabParticipants.tryEmit(participant)) {
            println("WARN [LuminaProtocolEngine] Dropped collaborator participant event for ${participant.participantId}")
        }
    }

    private fun emitChat(message: ChatMessage) {
        if (!_chat.tryEmit(message)) {
            println("WARN [LuminaProtocolEngine] Dropped chat message event")
        }
    }

    override suspend fun sendCollaboratorCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean): Result<Unit> =
        runCatching {
            requireConnected("Collaborator cursor")
            bridge.sendCollabCursor(participantId, name, x, y, active)
        }

    private val features = NativeSessionFeatures(
        backend = BridgeNativeSessionFeatureBackend(bridge),
        generation = { sessionGeneration },
        connected = { isConnected },
        checkPermission = { operation -> requireConnected(operation) },
    )

    override val scrollDirectionHandledByHost: Boolean get() = true
    override suspend fun sendChat(text: String): Result<Unit> = features.execute("Chat") { sendChat(text) }
    override suspend fun captureScreenshot(): Result<VideoFrame> = features.execute("Screenshot") { captureScreenshot() }
    override suspend fun sendWhiteboard(pathsJson: String): Result<Unit> = features.execute("Shared drawing") { sendWhiteboard(pathsJson) }
    override val supportsSwitchSides: Boolean
        get() = isConnected && latestDesktopSnapshot?.supportsSessionAction(SWITCH_SIDES_CAPABILITY) == true
    override val supportsSessionTransfer: Boolean
        get() = isConnected && latestDesktopSnapshot?.supportsSessionAction(SESSION_TRANSFER_CAPABILITY) == true

    override suspend fun requestSwitchSides(): Result<Unit> = if (supportsSwitchSides) {
        features.execute("Switch sides") { requestSwitchSides() }
    } else {
        unsupportedProtocolOperation("This computer does not support switching sides")
    }
    override suspend fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?): Result<Unit> =
        if (supportsSessionTransfer) {
            features.execute("Session transfer") { sendSessionTransfer(transferId, fromDevice, toDevice, message) }
        } else {
            unsupportedProtocolOperation("This computer does not support session transfer")
        }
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

    override suspend fun sendInputEventForFrame(event: InputEvent, timestampUs: Long?): Result<Unit> = controlOperation("Input") {
        bridge.sendInput(attachPresentedFrame(bridge.serializeInput(event), timestampUs))
    }

    private val companionJson = Json { ignoreUnknownKeys = true }
    override suspend fun loadCompanionIcons(hashes: List<String>): Result<List<DesktopCompanionAsset>> = runCatching {
        requireConnected("Companion icons")
        if (transport != TransportType.QUIC) throw UnsupportedProtocolOperation("Companion icons require direct QUIC")
        val resolver = connection.companionAssets ?: throw UnavailableProtocolOperation("The session connection is unavailable.")
        resolver.load(hashes)
    }.onFailure { if (it is CancellationException) throw it }

    private val desktopSnapshotCache = CompanionSnapshotCache()
    private val latestDesktopSnapshot: DesktopCompanionSnapshot? get() = desktopSnapshotCache.current()

    /** This session's notification-content subscription (N06 wire gate); set by UI, read on IO. */
    @kotlin.concurrent.Volatile
    private var notificationContentSubscribed = false

    override fun setNotificationContentSubscription(enabled: Boolean) {
        notificationContentSubscribed = enabled
    }

    override suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> =
        invokeDesktopCompanion(DesktopCompanionAction(type = "snapshot")).map { it.snapshot }

    override suspend fun fetchStreamPerformance(): Result<DesktopCompanionStreamPerformance> =
        invokeDesktopCompanion(DesktopCompanionAction("snapshot", "stream_performance")).mapCatching {
            it.snapshot.streamPerformance ?: error("This computer does not support performance comparison.")
        }

    private fun scopeDesktopAction(action: DesktopCompanionAction): DesktopCompanionAction = if (action.isStreamPerformanceRequest) {
        action.copy(generation = null, revision = null)
    } else {
        latestDesktopSnapshot?.let(action::scopedTo) ?: action
    }

    override suspend fun invokeDesktopAction(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> =
        invokeDesktopCompanion(scopeDesktopAction(action)).map { it.snapshot }

    override suspend fun invokeDesktopActionCorrelated(action: DesktopCompanionAction): Result<DesktopCompanionActionResult> =
        invokeDesktopCompanion(scopeDesktopAction(action))

    override suspend fun setDesktopVideoEnabled(enabled: Boolean): Result<Unit> = runCatching<Unit> {
        if (latestDesktopSnapshot?.capabilities?.contains("video_intent") == false) {
            invokeDesktopAction(DesktopCompanionAction("video", enabled.toString())).getOrThrow()
        } else {
            if (transport != TransportType.QUIC) {
                throw UnsupportedProtocolOperation("Native video intent requires direct QUIC")
            }
            requireConnected("Video")
            val request = desktopSnapshotCache.begin(connectionGeneration.current())
            val action = DesktopCompanionAction(
                type = "video_intent",
                target = enabled.toString(),
                notificationContent = notificationContentSubscribed.takeIf { it },
            )
            val response = companionJson.decodeFromString<CompanionWireResponse>(
                withContext(Dispatchers.IO) {
                    bridge.desktopCompanionRequest(companionJson.encodeToString(action))
                },
            )
            response.requireAppliedVideoIntent()
            desktopSnapshotCache.setVideoEnabled(request, enabled)
        }
    }.onFailure { error -> if (error is CancellationException) throw error }

    private suspend fun invokeDesktopCompanion(action: DesktopCompanionAction): Result<DesktopCompanionActionResult> = runCatching {
        if (transport != TransportType.QUIC) {
            throw UnsupportedProtocolOperation("Desktop companion requires direct QUIC")
        }
        requireConnected("Desktop companion")
        val generation = connectionGeneration.current()
        val request = desktopSnapshotCache.begin(generation)
        val previousSnapshot = request.previous
        if (action.kind.permission == DesktopCompanionPermission.INPUT ||
            action.kind.permission == DesktopCompanionPermission.INPUT_AND_CLIPBOARD
        ) {
            requireControl()
        }
        // The notification-content opt-in rides every request, and only
        // when subscribed: the field stays absent otherwise so legacy hosts
        // and unsubscribed sessions see the exact old wire shape.
        val catalogAction = action.acknowledgeCatalogFrom(previousSnapshot)
        val wireAction = if (notificationContentSubscribed) catalogAction.copy(notificationContent = true) else catalogAction
        val response = companionJson.decodeFromString<CompanionWireResponse>(
            withContext(Dispatchers.IO) {
                bridge.desktopCompanionRequest(companionJson.encodeToString(wireAction))
            },
        )
        if (!isConnected || !connectionGeneration.isCurrent(generation)) {
            throw UnavailableProtocolOperation("The session connection is unavailable.")
        }
        val returned = response.requireSupportedSnapshot()
        val snapshot = if (action.isStreamPerformanceRequest) {
            returned.restoreCatalogFrom(previousSnapshot)
        } else {
            desktopSnapshotCache.complete(request, returned)
        }
        // Keep the host's correlation echo alongside the snapshot so callers
        // can match an acknowledgment to the submission that caused it.
        DesktopCompanionActionResult(snapshot = snapshot, operationId = response.operationId)
    }.onFailure { error ->
        if (error is CancellationException) throw error
    }

    override suspend fun sendTextInput(text: String): Result<Unit> = controlOperation("Text input") {
        bridge.sendTextInput(text)
    }

    override suspend fun sendPasteText(text: String): Result<Unit> = controlOperation("Paste input") {
        bridge.sendInput(attachPresentedFrame(bridge.serializeInput(InputEvent.PasteText(text)), presentedFrameUs.value))
    }

    override suspend fun setReverseScroll(enabled: Boolean): Result<Unit> = controlOperation("Scroll direction") {
        bridge.setReverseScroll(enabled)
    }

    override suspend fun sendPowerAction(action: PowerAction): Result<Unit> = runCatching {
        requireConnected("Power action")
        bridge.sendPowerAction(action.wireName)
    }

    override suspend fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String): Result<Unit> =
        runCatching {
            requireConnected("Stream configuration")
            // Native QUIC quality belongs to this viewer. Shared MoQ publication
            // changes still require the mouse and keyboard owner's lease.
            if (transport != TransportType.QUIC) requireControl()
            withContext(Dispatchers.IO) {
                bridge.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
            }
        }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        requireConnected("Clipboard")
        bridge.sendClipboardPayload(
            text = data.text,
            mimeType = data.imageMimeType,
            imageData = data.imageBytes,
        )
    }

    override suspend fun cancelFileTransfer(transferId: String): Result<Unit> = try {
        withContext(Dispatchers.IO) { bridge.cancelFileTransfer(transferId) }
        Result.success(Unit)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> {
        val generation = connectionGeneration.current()
        return nativeFileTransferAdmission(
            checkAdmission = {
                requireConnected("File transfer")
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

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = try {
        requireConnected("Remote directory listing")
        Result.success(withContext(Dispatchers.IO) { bridge.fetchRemoteDirectory(path) })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> {
        val generation = connectionGeneration.current()
        return nativeFileTransferAdmission(
            checkAdmission = {
                requireConnected("Remote file download")
                check(connectionGeneration.isCurrent(generation)) { "The session connection changed. Try again." }
            },
            admit = { bridge.requestRemoteFileDownload(remotePath) },
            cancel = bridge::cancelFileTransfer,
            prepare = { com.lumina.engine.files.LocalReceivedFiles.recover().getOrThrow() },
        )
    }

    override suspend fun downloadRemoteFolder(remotePath: String): Result<FileTransferHandle> = nativeFileTransferAdmission(
        checkAdmission = { requireConnected("Folder download") },
        admit = { bridge.requestRemoteFolderDownload(remotePath, com.lumina.engine.platform.resolveFolderReceiveCache()) },
        cancel = bridge::cancelFileTransfer,
    )

    override suspend fun uploadFolderToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        nativeFileTransferAdmission(
            checkAdmission = { requireConnected("Folder upload") },
            admit = { bridge.uploadFolder(localPath, remoteDirectory) },
            cancel = bridge::cancelFileTransfer,
        )

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        nativeFileTransferAdmission(
            checkAdmission = { requireConnected("File upload") },
            admit = { bridge.startFileTransferTo(localPath, TransferDirection.UPLOAD.name, remoteDirectory) },
            cancel = bridge::cancelFileTransfer,
        )

    override suspend fun selectDisplay(index: Int): Result<Unit> = controlOperation("Display selection") {
        bridge.selectDisplay(index)
        _displays.value = bridge.getDisplays()
    }

    override suspend fun selectDisplay(display: RemoteDisplay): Result<DisplaySelectionOutcome> {
        val generation = sessionGeneration
        return selectNativeDisplay(presentedFrameUs, { isConnected && sessionGeneration == generation }) {
            bridge.selectDisplayConfirmed(display.index, display.name)
        }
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

    private suspend fun requireControl() {
        // MoQT currently uses its separate legacy control path.
        if (transport == TransportType.QUIC) {
            val owner = connection.controlLease ?: throw UnavailableProtocolOperation("The session connection is unavailable.")
            owner.ensure()
            requireConnected("Control")
            if (connection.controlLease !== owner) throw UnavailableProtocolOperation("The session connection is unavailable.")
        }
    }

    private suspend fun controlOperation(operation: String, send: () -> Unit): Result<Unit> = runCatching {
        requireConnected(operation)
        requireControl()
        send()
    }.onFailure { error -> if (error is CancellationException) throw error }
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

    fun retire(publish: () -> Unit = {}): Long = lock.withLock {
        val retired = ++currentGeneration
        publish()
        retired
    }

    fun isCurrent(generation: Long): Boolean = lock.withLock {
        currentGeneration == generation
    }

    /** The session token live callbacks currently publish under. */
    fun current(): Long = lock.withLock { currentGeneration }

    /** Retires one current owner and publishes its terminal state in the same critical section. */
    fun retireIfCurrent(generation: Long, publish: () -> Unit): Boolean = lock.withLock {
        if (currentGeneration != generation) {
            false
        } else {
            ++currentGeneration
            publish()
            true
        }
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
internal fun connectionCertificatePath(certificate: String?, configuredPath: String?, stage: (String) -> String?): String? =
    if (certificate != null) {
        requireNotNull(stage(certificate)) { "Could not stage paired host certificate" }
    } else {
        configuredPath
    }
