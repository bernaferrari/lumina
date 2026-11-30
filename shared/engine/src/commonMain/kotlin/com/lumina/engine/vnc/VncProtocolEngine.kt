package com.lumina.engine.vnc

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VncAuthMode
import com.lumina.engine.platform.OwnedVncFrame
import com.lumina.engine.platform.OwnedVncSession
import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.RustVncCursor
import com.lumina.engine.platform.VncConnectOptions
import com.lumina.engine.platform.VncDesktop
import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.platform.toRemoteDisplay
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.ConnectionGenerationGuard
import com.lumina.engine.protocol.FailedProtocolOperation
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferSnapshots
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import com.lumina.engine.protocol.RemoteDesktopSessionBackend
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.UnavailableProtocolOperation
import com.lumina.engine.protocol.UnsupportedProtocolOperation
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.protocol.requireConnected
import com.lumina.engine.protocol.unsupportedProtocolOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.math.min
import kotlin.time.Clock

/** RFB 3.8 viewer — Rust [lumina-vnc] TCP/SSH client on every platform. */
class VncProtocolEngine(
    /**
     * Outer scope used to run the frame/session pump. The engine does NOT own this scope; it
     * launches a cancellable child ([sessionJob]) and cancels that child in [disconnect], so the
     * scope survives disconnect and can be reused for reconnect. The previous self-managed
     * `CoroutineScope(SupervisorJob())` was never torn down and leaked.
     */
    private val scope: CoroutineScope,
) : ProtocolEngine {
    override val transport: TransportType = TransportType.VNC
    private val connectionGeneration = ConnectionGenerationGuard()
    override val sessionGeneration: Long get() = connectionGeneration.current()

    @Volatile
    override var isConnected: Boolean = false
        private set

    private var sessionJob: Job? = null
    private var nativeSessionBackend: RemoteDesktopSessionBackend? = null

    internal constructor(scope: CoroutineScope, nativeSessionBackend: RemoteDesktopSessionBackend) : this(scope = scope) {
        this.nativeSessionBackend = nativeSessionBackend
    }

    @Volatile
    private var nativeConnection: VncConnection? = null
    private var backendOpen = false
    private var latestFrameTimestampUs = 0L

    private val _videoFrames = MutableStateFlow<VideoFrame?>(null)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    private var reconnectAttempts = 0

    @Volatile
    private var lastSession: NegotiatedSession? = null

    @Volatile
    private var recoveryGeneration = 0L
    private val appForeground = MutableStateFlow(true)

    // Mid-session transport failures retry openSession like the RDP engine;
    // exhaustion is reported through connectionEvents instead of crashing into
    // the scope's CoroutineExceptionHandler (a println) and freezing the UI.
    private var connectionEventsChannel = Channel<ConnectionEvent>(capacity = Channel.UNLIMITED)
    private var clipboardJob: Job? = null
    private val remoteCursor = MutableStateFlow<RemoteCursor?>(null)

    override fun observeRemoteCursor(): Flow<RemoteCursor?> = remoteCursor.asStateFlow()

    override fun setAppForeground(foreground: Boolean) {
        appForeground.value = foreground
    }

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.filterNotNull()

    private val fileTransfers = FileTransferSnapshots("vnc")

    override fun observeFileTransfers(): Flow<List<FileTransferProgress>> = fileTransfers.snapshots

    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    /** Session lifecycle events (reconnect attempts, unrecoverable failures). */
    override fun observeConnectionEvents(): Flow<ConnectionEvent> = connectionEventsChannel.receiveAsFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = suspendRunCatching {
        // Any previous session is torn down first; a teardown failure must not
        // block the fresh attempt.
        disconnect()
        lastSession = session
        reconnectAttempts = 0
        openSession(session)
    }.onFailure { error ->
        // Closing the screen cancels its coroutine; never turn that cancellation
        // into a connection failure that triggers automatic retry.
        if (error is CancellationException) throw error
    }

    private suspend fun openSession(session: NegotiatedSession, recoveryOwner: Long? = null) = withContext(Dispatchers.IO) {
        if (recoveryOwner != null) {
            if (!awaitRecoveryForeground(session, recoveryOwner)) throw CancellationException("Recovery owner retired")
            // Count a retry only when it is admitted to native contact, after all visibility waits.
            reconnectAttempts++
        }
        val generation = connectionGeneration.begin()
        nativeSessionBackend?.let { backend ->
            backend.open(session)
            backendOpen = true
            currentCoroutineContext().ensureActive()
            isConnected = true
            if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
            sessionJob = scope.launch { pumpFrames(generation) }
            return@withContext
        }
        val endpoint =
            parseVncEndpoint(session.hostAddress)
                ?: error("VNC host address missing (expected vnc://host:5900 or host:5900)")
        val sidecarOnly = session.sshTunnel?.sidecarOnly == true
        val native = PlatformRust.openVncSession(
            VncConnectOptions(
                endpoint = buildRustVncEndpoint(endpoint),
                password = session.vncPassword ?: endpoint.password,
                username = session.vncUsername,
                authMode = session.vncAuthMode.toRust(),
                sshTunnel = session.sshTunnel?.takeUnless { sidecarOnly }?.toRust(),
                useTls = session.useTls,
                pinnedFingerprint = session.vncTlsFingerprint.takeIf { session.useTls },
            ),
        )
        var installed = false
        try {
            val connection = VncConnection(
                native = native,
                generation = generation,
                tunnel = session.sshTunnel,
                useMacClipboardScripts = session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
                    (session.vncAuthMode == VncAuthMode.AUTO && !sidecarOnly),
                pasteModifier = if (session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
                    (session.vncAuthMode == VncAuthMode.AUTO && !session.vncUsername.isNullOrBlank() && !sidecarOnly)
                ) {
                    KEY_SUPER_L
                } else {
                    KEY_CONTROL_L
                },
            )
            val desktop = native.desktop()
            currentCoroutineContext().ensureActive()
            installed = connectionGeneration.publishIfCurrent(generation) {
                nativeConnection = connection
                remoteCursor.value = null
                publishDesktop(desktop)
                _metrics.value = _metrics.value.copy(resolution = Resolution(desktop.width, desktop.height))
                isConnected = true
                if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
                sessionJob = scope.launch(Dispatchers.IO) { pumpFrames(generation, connection) }
                if (connection.tunnel != null) {
                    clipboardJob = scope.launch(Dispatchers.IO) { watchClipboard(connection) }
                }
            }
            if (!installed) throw CancellationException("VNC connection retired during open")
        } finally {
            if (!installed) native.close()
        }
    }

    override suspend fun disconnect(): Result<Unit> = suspendRunCatching {
        var retiringJob: Job? = null
        var retiringConnection: VncConnection? = null
        connectionGeneration.retire {
            val hadSession = lastSession != null || sessionJob != null || nativeConnection != null || backendOpen
            fileTransfers.interruptActive()
            recoveryGeneration++
            lastSession = null
            reconnectAttempts = 0
            retiringJob = sessionJob
            sessionJob = null
            retiringConnection = nativeConnection
            nativeConnection = null
            clipboardJob?.cancel()
            clipboardJob = null
            isConnected = false
            _videoFrames.value = null
            remoteCursor.value = null
            _displays.value = emptyList()
            _metrics.value = StreamMetrics()
            if (hadSession) closeConnectionEvents()
        }
        retiringJob?.cancel()
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { retiringConnection?.native?.close() }
            retiringJob?.join()
            closeBackend()
        }
    }

    private suspend fun closeBackend() {
        if (!backendOpen) return
        backendOpen = false
        withContext(NonCancellable + Dispatchers.IO) {
            nativeSessionBackend?.close()
        }
    }

    private suspend fun retireForRecovery(generation: Long, connection: VncConnection?): Boolean {
        val retired = connectionGeneration.retireIfCurrent(generation) {
            nativeConnection = null
            clipboardJob?.cancel()
            clipboardJob = null
        }
        if (!retired) return false
        withContext(NonCancellable + Dispatchers.IO) {
            connection?.native?.close()
            closeBackend()
        }
        return true
    }

    private suspend fun watchClipboard(connection: VncConnection) {
        while (currentCoroutineContext().isActive && connectionGeneration.isCurrent(connection.generation)) {
            delay(1_000)
            try {
                pollRemoteClipboardImage(connection)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Finder or an explicit clipboard operation can retry and show the failure.
                return
            }
        }
    }

    /**
     * Completes the current connection-event stream (after draining buffered events) and arms
     * a fresh channel, so a reused engine's next session stays observable for new collectors.
     */
    private fun closeConnectionEvents() {
        val channel = connectionEventsChannel
        connectionEventsChannel = Channel(Channel.UNLIMITED)
        channel.close()
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = suspendRunCatching {
        val connection = requireNativeConnection("Display selection")
        withContext(Dispatchers.IO) {
            if (!connection.viewport.beginChange()) {
                throw UnavailableProtocolOperation("Wait for the current display selection to finish.")
            }
            try {
                connection.native.selectDisplay(index)
            } catch (error: Exception) {
                connection.viewport.rejectChange()
                throw error
            }
        }
    }

    override val presentedFrameTimestampUs: Long?
        get() = nativeConnection?.viewport?.presentedTimestamp()

    override fun noteFramePresented(timestampUs: Long?) {
        nativeConnection?.viewport?.notePresented(timestampUs)
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = sendInputEventForFrame(event, presentedFrameTimestampUs)

    override suspend fun sendInputEventForFrame(event: InputEvent, timestampUs: Long?): Result<Unit> = suspendRunCatching {
        val connection = requireNativeConnection("Input")
        connection.viewport.send(timestampUs) { revision -> sendInput(connection, event, revision) }
        connectionGeneration.publishIfCurrent(connection.generation) { updateCursorPosition(connection) }
    }

    private fun sendInput(connection: VncConnection, event: InputEvent, revision: ULong) {
        val native = connection.native
        when (event) {
            is InputEvent.MouseMove -> {
                connection.pointerX = event.x
                connection.pointerY = event.y
                native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask, revision)
            }
            is InputEvent.MouseButton -> {
                val bit =
                    when (event.button) {
                        0 -> 1
                        1 -> 4
                        2 -> 2
                        else -> 1 shl event.button.coerceAtMost(7)
                    }
                connection.buttonMask = if (event.pressed) connection.buttonMask or bit else connection.buttonMask and bit.inv()
                native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask, revision)
            }
            is InputEvent.MouseScroll -> {
                sendWheel(connection, revision, event.deltaY, negative = 8, positive = 16)
                sendWheel(connection, revision, event.deltaX, negative = 32, positive = 64)
            }
            is InputEvent.Key -> native.sendKey(event.keyCode, event.pressed, revision)
            is InputEvent.Text ->
                forEachVncTextKeysym(event.text) { keysym ->
                    native.sendKey(keysym, true, revision)
                    native.sendKey(keysym, false, revision)
                }
            is InputEvent.PasteText -> pasteViaClipboard(connection, event.text, revision)
            is InputEvent.Touch -> {
                when (event.action) {
                    com.lumina.engine.protocol.TouchAction.DOWN,
                    com.lumina.engine.protocol.TouchAction.MOVE,
                    -> {
                        connection.pointerX = event.x.toInt()
                        connection.pointerY = event.y.toInt()
                        native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask, revision)
                    }
                    com.lumina.engine.protocol.TouchAction.UP -> {
                        connection.pointerX = event.x.toInt()
                        connection.pointerY = event.y.toInt()
                        connection.buttonMask = 0
                        native.sendPointer(connection.pointerX, connection.pointerY, 0, revision)
                    }
                    com.lumina.engine.protocol.TouchAction.CANCEL -> {
                        connection.buttonMask = 0
                        native.sendPointer(connection.pointerX, connection.pointerY, 0, revision)
                    }
                }
            }
            is InputEvent.Stylus -> {
                connection.pointerX = event.x.toInt()
                connection.pointerY = event.y.toInt()
                val pressed =
                    event.action != com.lumina.engine.protocol.TouchAction.UP &&
                        event.action != com.lumina.engine.protocol.TouchAction.CANCEL
                connection.buttonMask = if (pressed) 1 else 0
                native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask, revision)
            }
        }
    }

    private fun sendWheel(connection: VncConnection, revision: ULong, delta: Int, negative: Int, positive: Int) {
        if (delta == 0) return
        val bit = if (delta < 0) negative else positive
        repeat(kotlin.math.abs(delta.coerceIn(-32, 32))) {
            connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask or bit, revision)
            connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask, revision)
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = suspendRunCatching {
        val connection = requireNativeConnection("Clipboard")
        val native = connection.native
        val text = data.text.orEmpty()
        if (text.isEmpty() && !data.hasImage) {
            throw FailedProtocolOperation("Clipboard payload is empty")
        }
        if (text.isNotEmpty()) {
            withContext(Dispatchers.IO) { native.sendClipboard(text) }
        }
        val imageBytes = data.imageBytes
        if (imageBytes != null && imageBytes.isNotEmpty()) {
            val sentNatively =
                suspendRunCatching {
                    withContext(Dispatchers.IO) { native.sendClipboardImage(imageBytes, data.imageMimeType) }
                }.isSuccess
            if (!sentNatively) {
                openSftpIfConfigured(connection)
            }
            if (!sentNatively && native.sftpIsOpen()) {
                val ext =
                    when {
                        data.imageMimeType?.contains("png", ignoreCase = true) == true -> "png"
                        data.imageMimeType?.contains("jpeg", ignoreCase = true) == true ||
                            data.imageMimeType?.contains("jpg", ignoreCase = true) == true -> "jpg"
                        else -> "png"
                    }
                val remotePath =
                    if (connection.useMacClipboardScripts) {
                        "/tmp/lumina-clipboard-${Clock.System.now().toEpochMilliseconds()}.$ext"
                    } else {
                        "C:/Windows/Temp/lumina-clipboard-${Clock.System.now().toEpochMilliseconds()}.$ext"
                    }
                withContext(Dispatchers.IO) { native.sftpUploadBytes(imageBytes, remotePath) }
                val script =
                    if (connection.useMacClipboardScripts) {
                        VncSshClipboardImage.sendScript(remotePath, ext)
                    } else {
                        VncWindowsClipboardImage.sendScript(remotePath)
                    }
                withContext(Dispatchers.IO) { native.sshExec(script) }
            } else if (!sentNatively) {
                error(
                    "VNC image clipboard requires Extended Clipboard (macOS Screen Sharing / TightVNC) " +
                        "or an SSH tunnel with SFTP",
                )
            }
        }
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = suspendRunCatching {
        val connection = requireNativeConnection("Remote directory listing")
        if (connection.tunnel == null) {
            throw UnsupportedProtocolOperation("VNC remote directories require an SSH tunnel")
        }
        val listing = withContext(Dispatchers.IO) {
            ensureSftpOpen(connection)
            connection.native.sftpList(path)
        }
        RemoteDirectoryListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.take(4096).map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                )
            },
            truncated = listing.entries.size > 4096,
        )
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> {
        if (request.direction != TransferDirection.UPLOAD) return unsupportedProtocolOperation("Use Remote files to download a file")
        return uploadFileToRemote(request.path, "")
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> {
        val connection = nativeConnection
        if (connection?.tunnel == null) {
            return unsupportedProtocolOperation("VNC file transfers require an SSH tunnel.")
        }
        suspendRunCatching { requireNativeConnection("Remote file download", connection) }
            .getOrElse { return Result.failure(it) }
        val fileName = suspendRunCatching { vncDownloadFileName(remotePath) }.getOrElse { return Result.failure(it) }
        return fileTransfers.blockingDownload(fileName) {
            withContext(Dispatchers.IO) {
                ensureSftpOpen(connection)
                connection.native.receiveFile(remotePath, fileName, "${resolveIncomingDirectory()}/$fileName")
            }
        }
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
        val connection = nativeConnection
        if (connection?.tunnel == null) {
            return unsupportedProtocolOperation("VNC file transfers require an SSH tunnel.")
        }
        suspendRunCatching { requireNativeConnection("File upload", connection) }
            .getOrElse { return Result.failure(it) }
        val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
        return fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
            ensureSftpOpen(connection)
            val remotePath = if (remoteDirectory.isBlank()) fileName else "${remoteDirectory.trimEnd('/')}/$fileName"
            withContext(Dispatchers.IO) { connection.native.sftpUpload(localPath, remotePath) }
        }
    }

    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    private fun requireNativeConnection(operation: String, connection: VncConnection? = nativeConnection): VncConnection {
        requireConnected(operation)
        if (connection == null || !connectionGeneration.isCurrent(connection.generation)) {
            throw UnavailableProtocolOperation("$operation requires an active VNC connection")
        }
        return connection
    }

    private suspend fun openSftpIfConfigured(connection: VncConnection) = connection.sftpOpenMutex.withLock {
        if (!connection.native.sftpIsOpen()) connection.tunnel?.let { connection.native.sftpOpen(it.toRust()) }
    }

    private suspend fun ensureSftpOpen(connection: VncConnection) {
        openSftpIfConfigured(connection)
        if (!connection.native.sftpIsOpen()) {
            throw FailedProtocolOperation("VNC SFTP session could not be opened")
        }
    }

    private suspend fun pollRemoteClipboardImage(connection: VncConnection) {
        openSftpIfConfigured(connection)
        currentCoroutineContext().ensureActive()
        if (!connection.native.sftpIsOpen()) return
        val exportScript: String
        val remotePath: String
        val maxBytes: Long
        if (connection.useMacClipboardScripts) {
            exportScript = VncSshClipboardImage.exportToRemoteScript
            remotePath = VncSshClipboardImage.REMOTE_CLIP_PATH
            maxBytes = VncSshClipboardImage.MAX_BYTES
        } else {
            exportScript = VncWindowsClipboardImage.exportToRemoteScript
            remotePath = VncWindowsClipboardImage.REMOTE_CLIP_PATH
            maxBytes = VncWindowsClipboardImage.MAX_BYTES
        }
        val size = connection.native.sshExec(exportScript).output.trim().toLongOrNull() ?: 0
        if (size !in 1..maxBytes) {
            connection.lastRemoteClipImage = null
            return
        }
        currentCoroutineContext().ensureActive()
        val bytes = connection.native.sftpReadBytes(remotePath, maxBytes) ?: return
        if (bytes.isEmpty() || bytes.contentEquals(connection.lastRemoteClipImage)) return
        currentCoroutineContext().ensureActive()
        connection.lastRemoteClipImage = bytes
        connectionGeneration.publishIfCurrent(connection.generation) {
            _clipboard.tryEmit(ClipboardPayload(imageBytes = bytes, imageMimeType = "image/png"))
        }
    }

    private fun pasteViaClipboard(connection: VncConnection, text: String, revision: ULong) {
        if (text.isEmpty()) return
        val native = connection.native
        native.sendClipboard(text)
        val modifier = connection.pasteModifier
        native.sendKey(modifier, true, revision)
        try {
            native.sendKey(KEY_V, true, revision)
            native.sendKey(KEY_V, false, revision)
        } finally {
            native.sendKey(modifier, false, revision)
        }
    }

    private fun publishDesktop(desktop: VncDesktop) {
        _displays.value = desktop.displays.map { it.toRemoteDisplay() }.ifEmpty {
            listOf(
                RemoteDisplay(
                    index = 0,
                    width = desktop.width,
                    height = desktop.height,
                    name = desktop.name.ifBlank { "VNC Display" },
                    primary = true,
                ),
            )
        }
    }

    private fun pollNativeFrame(connection: VncConnection): OwnedVncFrame? = connection.native.poll(
        onClipboard = { text ->
            if (text.isNotEmpty()) {
                connectionGeneration.publishIfCurrent(connection.generation) {
                    _clipboard.tryEmit(ClipboardPayload(text = text))
                }
            }
        },
        onClipboardImage = { png ->
            if (png.isNotEmpty()) {
                connectionGeneration.publishIfCurrent(connection.generation) {
                    _clipboard.tryEmit(ClipboardPayload(imageBytes = png, imageMimeType = "image/png"))
                }
            }
        },
    )

    private suspend fun pumpFrames(generation: Long, connection: VncConnection? = null) {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (currentCoroutineContext().isActive && connectionGeneration.isCurrent(generation)) {
                val ownedFrame = connection?.let(::pollNativeFrame)
                val frame = if (connection == null) nativeSessionBackend?.poll() else ownedFrame?.picture
                val now = Clock.System.now().toEpochMilliseconds()
                val reportFps = now - windowStart >= 1_000
                val extent = frame?.let { Resolution(it.width, it.height) }
                val desktop = if (reportFps || extent != null && extent != _metrics.value.resolution) {
                    connection?.native?.desktop()
                } else {
                    null
                }
                val cursor = connection?.native?.cursorChange()
                if (!connectionGeneration.publishIfCurrent(generation) {
                        if (frame != null && extent != null) {
                            val timestampUs = maxOf(now * 1_000, latestFrameTimestampUs + 1)
                            latestFrameTimestampUs = timestampUs
                            if (ownedFrame != null) {
                                connection.viewport.recordFrame(ownedFrame.viewportRevision, timestampUs) {
                                    connection.pointerX = 0
                                    connection.pointerY = 0
                                    connection.buttonMask = 0
                                }
                            }
                            _videoFrames.value = frame.copy(timestampUs = timestampUs)
                            _metrics.value = _metrics.value.copy(resolution = extent)
                            frames++
                        }
                        if (desktop != null) publishDesktop(desktop)
                        if (cursor != null) updateCursorImage(connection, cursor)
                        if (reportFps) _metrics.value = _metrics.value.copy(fps = frames.toDouble())
                    }
                ) {
                    return
                }
                if (reportFps) {
                    frames = 0
                    windowStart = now
                }
                if (connection == null) delay(16) else kotlinx.coroutines.yield()
            }
        } catch (_: CancellationException) {
            // Expected on disconnect.
        } catch (error: Throwable) {
            if (!connectionGeneration.publishIfCurrent(generation) {
                    isConnected = false
                    _metrics.value = _metrics.value.copy(fps = 0.0)
                }
            ) {
                return
            }
            val recoveryOwner = recoveryGeneration
            if (retireForRecovery(generation, connection)) attemptReconnect(error, recoveryOwner)
        }
    }

    private fun updateCursorImage(connection: VncConnection, next: RustVncCursor) {
        if (next.width <= 0 || next.height <= 0 || next.rgba.isEmpty()) {
            remoteCursor.value = null
        } else {
            val shape = RemoteCursorShape(next.width, next.height, next.hotspotX, next.hotspotY, next.rgba)
            remoteCursor.value = RemoteCursor(0, true, 0f, 0f, shape)
            updateCursorPosition(connection)
        }
    }

    private fun updateCursorPosition(connection: VncConnection) {
        val cursor = remoteCursor.value ?: return
        val frame = _videoFrames.value ?: return
        remoteCursor.value = cursor.copy(
            x = connection.pointerX.toFloat() / frame.width.coerceAtLeast(1),
            y = connection.pointerY.toFloat() / frame.height.coerceAtLeast(1),
        )
    }

    private class VncConnection(
        val native: OwnedVncSession,
        val generation: Long,
        val tunnel: SshTunnelConfig?,
        val useMacClipboardScripts: Boolean,
        val pasteModifier: Int,
    ) {
        val sftpOpenMutex = Mutex()
        val viewport = VncPresentedViewport()
        var pointerX = 0
        var pointerY = 0
        var buttonMask = 0
        var lastRemoteClipImage: ByteArray? = null
    }

    /**
     * Mirrors the RDP engine's recovery, but never rethrows: budget exhaustion,
     * a missing session, or a failed retry is reported via
     * [ConnectionEvent.UnrecoverableError] so the ViewModel can surface ERROR
     * without an unhandled exception being swallowed by the scope handler.
     */
    private suspend fun awaitRecoveryForeground(session: NegotiatedSession, generation: Long): Boolean {
        appForeground.first { it }
        currentCoroutineContext().ensureActive()
        return recoveryGeneration == generation && lastSession === session
    }

    private suspend fun attemptReconnect(cause: Throwable, generation: Long) {
        val session = lastSession ?: return
        while (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
            if (!awaitRecoveryForeground(session, generation)) return
            val nextAttempt = reconnectAttempts + 1
            connectionEventsChannel.trySend(ConnectionEvent.Reconnecting(nextAttempt))
            delay(min(30_000L, 1_000L shl (nextAttempt - 1)))
            if (!awaitRecoveryForeground(session, generation)) return
            // Native cleanup may suspend. Admission inside openSession checks visibility and
            // ownership again before spending a retry or contacting the host.
            if (suspendRunCatching { openSession(session, recoveryOwner = generation) }.isSuccess) return
        }
        if (!awaitRecoveryForeground(session, generation)) return
        reconnectAttempts = 0
        connectionEventsChannel.trySend(ConnectionEvent.UnrecoverableError(cause))
    }

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val KEY_CONTROL_L = 0xFFE3
        private const val KEY_SUPER_L = 0xFFEB
        private const val KEY_V = 0x0076
    }
}

private fun buildRustVncEndpoint(endpoint: VncEndpoint): String {
    val passwordPrefix = endpoint.password?.let { "$it@" }.orEmpty()
    return "vnc://$passwordPrefix${endpoint.host}:${endpoint.port}"
}

private fun VncAuthMode.toRust(): String = when (this) {
    VncAuthMode.AUTO -> "AUTO"
    VncAuthMode.VNC_PASSWORD -> "VNC_PASSWORD"
    VncAuthMode.MACOS_LOGIN -> "MACOS_LOGIN"
    VncAuthMode.NONE -> "NONE"
}

private fun SshTunnelConfig.toRust() = com.lumina.engine.platform.VncSshConfig(
    host = host,
    port = port,
    username = username,
    password = password,
    privateKeyPath = com.lumina.domain.security.ImportedSshKeys.resolve(privateKeyPath),
    hostKeyFingerprint = hostKeyFingerprint,
    remoteHost = remoteHost,
    remotePort = remotePort,
)

internal fun vncDownloadFileName(remotePath: String): String {
    val fileName = remotePath.substringAfterLast('/').substringAfterLast('\\')
    require(fileName.isNotBlank() && fileName != "." && fileName != "..") { "Choose a file with a valid name to download." }
    return fileName
}

internal inline fun forEachVncTextKeysym(text: String, send: (Int) -> Unit) {
    var index = 0
    while (index < text.length) {
        val char = text[index++]
        val codePoint = when {
            char.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() ->
                ((char.code - 0xD800) shl 10) + (text[index++].code - 0xDC00) + 0x10000
            char.isSurrogate() -> continue
            else -> char.code
        }
        val keysym = when (codePoint) {
            0x08 -> 0xFF08
            0x09 -> 0xFF09
            0x0A, 0x0D -> 0xFF0D
            0x1B -> 0xFF1B
            in 0x20..0x7E, in 0xA0..0xFF -> codePoint
            in 0x100..0x10FFFF -> 0x01000000 or codePoint
            else -> continue
        }
        send(keysym)
    }
}
