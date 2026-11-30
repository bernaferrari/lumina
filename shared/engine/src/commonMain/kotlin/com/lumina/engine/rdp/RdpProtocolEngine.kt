package com.lumina.engine.rdp

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.platform.OwnedRdpSession
import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.RdpConnectOptions
import com.lumina.engine.platform.RdpDesktop
import com.lumina.engine.platform.RustSftpListing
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
import com.lumina.engine.protocol.RemoteDesktopSessionBackend
import com.lumina.engine.protocol.RemoteDirShortcut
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

/** Microsoft RDP viewer — Rust [lumina-rdp] / IronRDP on desktop and Android. */
class RdpProtocolEngine(
    /**
     * Outer scope used to run the frame pump. The engine does NOT own this scope; it launches a
     * cancellable child ([sessionJob]) and cancels that child in [disconnect], so the scope
     * survives disconnect and can be reused for reconnect. The previous self-managed
     * `CoroutineScope(SupervisorJob())` was never torn down and leaked.
     */
    private val scope: CoroutineScope,
) : ProtocolEngine {
    override val transport: TransportType = TransportType.RDP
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
    private var nativeConnection: RdpConnection? = null
    private var backendOpen = false

    // Mid-session transport failures retry openSession like the VNC engine;
    // exhaustion is reported through connectionEvents instead of crashing.
    private var reconnectAttempts = 0
    private var lastSession: NegotiatedSession? = null

    @Volatile
    private var recoveryGeneration = 0L
    private val appForeground = MutableStateFlow(true)
    private val pendingNativeConnect = MutableStateFlow<Job?>(null)

    private var connectionEventsChannel = Channel<ConnectionEvent>(capacity = Channel.UNLIMITED)

    private val _videoFrames = MutableStateFlow<VideoFrame?>(null)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    override fun setAppForeground(foreground: Boolean) {
        appForeground.value = foreground
    }

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.filterNotNull()

    private val fileTransfers = FileTransferSnapshots("rdp")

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
            parseRdpEndpoint(session.hostAddress)
                ?: error("RDP host address missing (expected rdp://host:3389)")
        val owner = checkNotNull(currentCoroutineContext()[Job])
        check(pendingNativeConnect.compareAndSet(null, owner))
        val native = try {
            currentCoroutineContext().ensureActive()
            PlatformRust.openRdpSession(
                RdpConnectOptions(
                    host = endpoint.host,
                    port = endpoint.port,
                    username = session.rdpUsername ?: endpoint.username.orEmpty(),
                    password = session.rdpPassword ?: endpoint.password.orEmpty(),
                    domain = session.rdpDomain ?: endpoint.domain,
                    pinnedFingerprint = session.rdpTlsFingerprint,
                ),
            )
        } finally {
            pendingNativeConnect.compareAndSet(owner, null)
        }
        var installed = false
        try {
            val connection = RdpConnection(native = native, generation = generation, tunnel = session.sshTunnel)
            val desktop = native.desktop()
            currentCoroutineContext().ensureActive()
            installed = connectionGeneration.publishIfCurrent(generation) {
                nativeConnection = connection
                publishDesktop(desktop)
                _metrics.value = _metrics.value.copy(resolution = Resolution(desktop.width, desktop.height))
                isConnected = true
                if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
                sessionJob = scope.launch(Dispatchers.IO) { pumpFrames(generation, connection) }
            }
            if (!installed) throw CancellationException("RDP connection retired during open")
        } finally {
            if (!installed) native.close()
        }
    }

    override suspend fun disconnect(): Result<Unit> = suspendRunCatching {
        var retiringJob: Job? = null
        var retiringConnection: RdpConnection? = null
        connectionGeneration.retire {
            val hadSession = lastSession != null || sessionJob != null || nativeConnection != null || backendOpen
            fileTransfers.interruptActive()
            recoveryGeneration++
            pendingNativeConnect.value?.cancel()
            lastSession = null
            reconnectAttempts = 0
            retiringJob = sessionJob
            sessionJob = null
            retiringConnection = nativeConnection
            nativeConnection = null
            isConnected = false
            _videoFrames.value = null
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

    private suspend fun retireForRecovery(generation: Long, connection: RdpConnection?): Boolean {
        val retired = connectionGeneration.retireIfCurrent(generation) {
            nativeConnection = null
        }
        if (!retired) return false
        withContext(NonCancellable + Dispatchers.IO) {
            connection?.native?.close()
            closeBackend()
        }
        return true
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

    override suspend fun selectDisplay(index: Int): Result<Unit> = unsupportedProtocolOperation("RDP monitor selection is unavailable")

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = suspendRunCatching {
        val connection = requireNativeConnection("Input")
        withContext(Dispatchers.IO) {
            when (event) {
                is InputEvent.MouseMove -> {
                    connection.pointerX = event.x
                    connection.pointerY = event.y
                    connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask)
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
                    connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask)
                }
                is InputEvent.MouseScroll ->
                    connection.native.sendWheel(connection.pointerX, connection.pointerY, event.deltaX, event.deltaY)
                is InputEvent.Key -> {
                    rdpScanCode(event.keyCode)?.let { connection.native.sendKey(it, event.pressed) }
                }
                is InputEvent.Text -> connection.native.sendText(event.text)
                is InputEvent.PasteText -> pasteViaClipboard(connection, event.text)
                is InputEvent.Touch -> {
                    when (event.action) {
                        com.lumina.engine.protocol.TouchAction.DOWN,
                        com.lumina.engine.protocol.TouchAction.MOVE,
                        -> {
                            connection.pointerX = event.x.toInt()
                            connection.pointerY = event.y.toInt()
                            connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask)
                        }
                        com.lumina.engine.protocol.TouchAction.UP -> {
                            connection.pointerX = event.x.toInt()
                            connection.pointerY = event.y.toInt()
                            connection.buttonMask = 0
                            connection.native.sendPointer(connection.pointerX, connection.pointerY, 0)
                        }
                        com.lumina.engine.protocol.TouchAction.CANCEL -> {
                            connection.buttonMask = 0
                            connection.native.sendPointer(connection.pointerX, connection.pointerY, 0)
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
                    connection.native.sendPointer(connection.pointerX, connection.pointerY, connection.buttonMask)
                }
            }
        }
    }

    private fun pasteViaClipboard(connection: RdpConnection, text: String) {
        val controlScancode = 0x1D
        val vScancode = 0x2F
        connection.native.sendClipboardText(text)
        connection.native.sendKey(controlScancode, true)
        try {
            connection.native.sendKey(vScancode, true)
            connection.native.sendKey(vScancode, false)
        } finally {
            connection.native.sendKey(controlScancode, false)
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = suspendRunCatching {
        val connection = requireNativeConnection("Clipboard")
        val text = data.text.orEmpty()
        val imageBytes = data.imageBytes
        if (text.isEmpty() && (imageBytes == null || imageBytes.isEmpty())) {
            throw FailedProtocolOperation("Clipboard payload is empty")
        }
        withContext(Dispatchers.IO) {
            when {
                imageBytes != null && imageBytes.isNotEmpty() ->
                    connection.native.sendClipboardImage(imageBytes, data.imageMimeType)
                text.isNotEmpty() ->
                    connection.native.sendClipboardText(text)
                else -> Unit
            }
        }
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = suspendRunCatching {
        val connection = requireNativeConnection("Remote directory listing")
        when {
            path.isEmpty() ->
                RemoteDirectoryListing(
                    currentPath = "",
                    shortcuts =
                    buildList {
                        add(
                            RemoteDirShortcut(
                                id = "share",
                                label = "This device → LuminaShare",
                                path = SHARE_ROOT,
                            ),
                        )
                        if (connection.tunnel != null) {
                            add(
                                RemoteDirShortcut(
                                    id = "windows",
                                    label = "Windows PC (OpenSSH)",
                                    path = WINDOWS_ROOT,
                                ),
                            )
                        }
                    },
                )
            path == SHARE_ROOT || path.startsWith("$SHARE_ROOT/") -> {
                val subpath = path.removePrefix(SHARE_ROOT).trimStart('/')
                val listing = withContext(Dispatchers.IO) { connection.native.shareListDirectory(subpath) }
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
            path == WINDOWS_ROOT || path.startsWith("$WINDOWS_ROOT/") -> {
                val subpath = path.removePrefix(WINDOWS_ROOT).removePrefix("/")
                val listing = withContext(Dispatchers.IO) {
                    ensureSftpOpen(connection)
                    connection.native.sftpList(subpath.ifEmpty { "." })
                }
                mapSftpListing(listing, prefix = WINDOWS_ROOT)
            }
            else -> {
                val listing = withContext(Dispatchers.IO) { connection.native.shareListDirectory(path) }
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = suspendRunCatching {
        if (request.direction != TransferDirection.UPLOAD) {
            throw UnsupportedProtocolOperation(
                "RDP generic transfer does not support downloads; use downloadRemoteFile",
            )
        }
        val connection = requireNativeConnection("File transfer")
        val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
        fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
            if (connection.tunnel != null) {
                ensureSftpOpen(connection)
                withContext(Dispatchers.IO) { connection.native.sftpUpload(request.path, fileName) }
            } else {
                withContext(Dispatchers.IO) { connection.native.shareUploadLocal(request.path, fileName) }
            }
        }.getOrThrow()
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = suspendRunCatching {
        val connection = requireNativeConnection("Remote file download")
        val fileName = rdpDownloadFileName(remotePath)
        val windows = remotePath == WINDOWS_ROOT || remotePath.startsWith("$WINDOWS_ROOT/")
        val share = remotePath == SHARE_ROOT || remotePath.startsWith("$SHARE_ROOT/")
        if (!windows && !share) {
            throw UnsupportedProtocolOperation("RDP download path must be a listed share: or windows: path")
        }
        fileTransfers.blockingDownload(fileName) {
            withContext(Dispatchers.IO) {
                if (windows) ensureSftpOpen(connection)
                connection.native.receiveFile(remotePath, fileName, "${resolveIncomingDirectory()}/$fileName")
            }
        }.getOrThrow()
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
        val target =
            resolveRdpUploadTarget(remoteDirectory)
                ?: return unsupportedProtocolOperation(
                    "RDP upload target must be a listed share: or windows: directory",
                )
        val connection = try {
            requireNativeConnection("File upload")
        } catch (error: Throwable) {
            return Result.failure(error)
        }
        return suspendRunCatching {
            val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
            fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
                val remotePath =
                    if (target.directory.isBlank()) {
                        fileName
                    } else {
                        "${target.directory.trimEnd('/')}/$fileName"
                    }
                when (target.backend) {
                    RdpUploadBackend.WINDOWS_SFTP -> {
                        ensureSftpOpen(connection)
                        withContext(Dispatchers.IO) { connection.native.sftpUpload(localPath, remotePath) }
                    }
                    RdpUploadBackend.SHARE -> withContext(Dispatchers.IO) { connection.native.shareUploadLocal(localPath, remotePath) }
                }
            }.getOrThrow()
        }
    }

    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    private fun requireNativeConnection(operation: String, connection: RdpConnection? = nativeConnection): RdpConnection {
        requireConnected(operation)
        if (connection == null || !connectionGeneration.isCurrent(connection.generation)) {
            throw UnavailableProtocolOperation("$operation requires an active RDP connection")
        }
        return connection
    }

    private fun publishDesktop(desktop: RdpDesktop) {
        _displays.value = desktop.displays.map { it.toRemoteDisplay() }.ifEmpty {
            listOf(
                RemoteDisplay(
                    index = 0,
                    width = desktop.width,
                    height = desktop.height,
                    name = desktop.name.ifBlank { "RDP Desktop" },
                    primary = true,
                ),
            )
        }
    }

    private suspend fun ensureSftpOpen(connection: RdpConnection) {
        val tunnel = connection.tunnel
            ?: throw UnsupportedProtocolOperation("Windows RDP directories require an OpenSSH tunnel")
        withContext(Dispatchers.IO) {
            connection.sftpOpenMutex.withLock {
                if (!connection.native.sftpIsOpen()) {
                    connection.native.sftpOpen(tunnel.toRust())
                }
                if (!connection.native.sftpIsOpen()) {
                    throw FailedProtocolOperation("Windows RDP SFTP session could not be opened")
                }
            }
        }
    }

    private fun mapShareListing(listing: RustSftpListing, prefix: String): RemoteDirectoryListing {
        val current =
            if (listing.currentPath.isBlank() || listing.currentPath == ".") {
                prefix
            } else {
                "$prefix/${listing.currentPath.trimStart('/')}"
            }
        val parent =
            listing.parentPath?.let { parent ->
                if (parent.isBlank() || parent == ".") prefix else "$prefix/${parent.trimStart('/')}"
            }
        return RemoteDirectoryListing(
            currentPath = current,
            parentPath = parent,
            entries =
            listing.entries.take(4096).map { entry ->
                val entryPath =
                    if (entry.path.startsWith(prefix)) {
                        entry.path
                    } else {
                        "$prefix/${entry.path.trimStart('/')}"
                    }
                RemoteFileEntry(
                    name = entry.name,
                    path = entryPath,
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                )
            },
            truncated = listing.entries.size > 4096,
        )
    }

    private fun mapSftpListing(listing: RustSftpListing, prefix: String): RemoteDirectoryListing {
        val current =
            if (listing.currentPath.isBlank() || listing.currentPath == ".") {
                prefix
            } else {
                "$prefix/${listing.currentPath}"
            }
        val parent =
            listing.parentPath?.let { parent ->
                if (parent.isBlank() || parent == ".") prefix else "$prefix/$parent"
            }
        return RemoteDirectoryListing(
            currentPath = current,
            parentPath = parent,
            entries =
            listing.entries.take(4096).map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = "$prefix/${entry.path}",
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                )
            },
            truncated = listing.entries.size > 4096,
        )
    }

    private fun pollNativeFrame(connection: RdpConnection): VideoFrame? {
        val frame = connection.native.poll()
        connection.native.requestRemoteClipboard()
        connection.native.pollClipboardText()?.let { text ->
            if (text.isNotEmpty()) {
                connectionGeneration.publishIfCurrent(connection.generation) {
                    _clipboard.tryEmit(ClipboardPayload(text = text))
                }
            }
        }
        connection.native.pollClipboardImage()?.let { png ->
            if (png.isNotEmpty()) {
                connectionGeneration.publishIfCurrent(connection.generation) {
                    _clipboard.tryEmit(ClipboardPayload(imageBytes = png, imageMimeType = "image/png"))
                }
            }
        }
        return frame
    }

    private suspend fun pumpFrames(generation: Long, connection: RdpConnection? = null) {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        var nextDisplayRefresh = windowStart + 1_000
        try {
            while (currentCoroutineContext().isActive && connectionGeneration.isCurrent(generation)) {
                val backend = nativeSessionBackend
                val frame = if (connection == null) backend?.poll() else pollNativeFrame(connection)
                val now = Clock.System.now().toEpochMilliseconds()
                val desktop = if (connection != null && now >= nextDisplayRefresh) connection.native.desktop() else null
                val reportFps = now - windowStart >= 1_000
                if (!connectionGeneration.publishIfCurrent(generation) {
                        if (frame != null) {
                            val timestampUs = now * 1_000
                            _videoFrames.value = frame.copy(timestampUs = timestampUs)
                            frames++
                            _metrics.value = _metrics.value.copy(resolution = Resolution(frame.width, frame.height))
                        }
                        if (desktop != null) publishDesktop(desktop)
                        if (reportFps) _metrics.value = _metrics.value.copy(fps = frames.toDouble())
                    }
                ) {
                    return
                }
                if (reportFps) {
                    frames = 0
                    windowStart = now
                }
                if (desktop != null) nextDisplayRefresh = now + 1_000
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

    /**
     * Mirrors the VNC engine's recovery, but never rethrows: budget exhaustion
     * or a failed retry is reported via [ConnectionEvent.UnrecoverableError]
     * so the ViewModel can surface ERROR without an unhandled exception.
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

    private data class RdpConnection(
        val native: OwnedRdpSession,
        val generation: Long,
        val tunnel: SshTunnelConfig?,
        var pointerX: Int = 0,
        var pointerY: Int = 0,
        var buttonMask: Int = 0,
    ) {
        val sftpOpenMutex = Mutex()
    }

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 5
    }
}

internal data class RdpEndpoint(
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val domain: String? = null,
)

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

private const val SHARE_ROOT = "share:"
private const val WINDOWS_ROOT = "windows:"

internal fun rdpDownloadFileName(remotePath: String): String {
    val unprefixed = when {
        remotePath.startsWith(WINDOWS_ROOT) -> remotePath.removePrefix(WINDOWS_ROOT)
        remotePath.startsWith(SHARE_ROOT) -> remotePath.removePrefix(SHARE_ROOT)
        else -> remotePath
    }
    val fileName = unprefixed.substringAfterLast('/').substringAfterLast('\\')
    require(
        fileName.isNotBlank() &&
            fileName != "." &&
            fileName != ".." &&
            !fileName.contains(':') &&
            fileName.none { it.isISOControl() },
    ) { "Choose a file with a valid name to download." }
    return fileName
}

internal enum class RdpUploadBackend { SHARE, WINDOWS_SFTP }

internal data class RdpUploadTarget(val backend: RdpUploadBackend, val directory: String)

/**
 * Upload destinations must come from the directory model returned by this adapter.
 * An unqualified path used to be silently treated as a share-relative directory,
 * which made a caller believe it had selected a target that RDP never advertised.
 */
internal fun resolveRdpUploadTarget(remoteDirectory: String): RdpUploadTarget? {
    val normalized = remoteDirectory.trim()
    return when {
        normalized.isBlank() || normalized == SHARE_ROOT ->
            RdpUploadTarget(RdpUploadBackend.SHARE, "")
        normalized.startsWith("$SHARE_ROOT/") ->
            RdpUploadTarget(
                backend = RdpUploadBackend.SHARE,
                directory = normalized.removePrefix(SHARE_ROOT).trimStart('/'),
            )
        normalized == WINDOWS_ROOT ->
            RdpUploadTarget(RdpUploadBackend.WINDOWS_SFTP, "")
        normalized.startsWith("$WINDOWS_ROOT/") ->
            RdpUploadTarget(
                backend = RdpUploadBackend.WINDOWS_SFTP,
                directory = normalized.removePrefix(WINDOWS_ROOT).removePrefix("/"),
            )
        else -> null
    }
}

internal fun parseRdpEndpoint(raw: String?): RdpEndpoint? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim().removePrefix("rdp://")
    val credsAndHost = trimmed.split('@', limit = 2)
    val hostPart = if (credsAndHost.size == 2) credsAndHost[1] else credsAndHost[0]
    val creds = credsAndHost.getOrNull(0)?.takeIf { credsAndHost.size == 2 }
    val (host, port) =
        hostPart.split(':', limit = 2).let { parts ->
            parts[0] to (parts.getOrNull(1)?.toIntOrNull() ?: 3389)
        }
    val username = creds?.substringBefore(':')
    val password = creds?.substringAfter(':', "")
    return RdpEndpoint(
        host = host,
        port = port,
        username = username?.takeIf { it.isNotBlank() },
        password = password?.takeIf { it.isNotBlank() },
        domain = null,
    )
}
