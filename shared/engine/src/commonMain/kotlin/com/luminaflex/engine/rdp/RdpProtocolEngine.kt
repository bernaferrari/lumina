package com.luminaflex.engine.rdp

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.SshTunnelConfig
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.platform.PlatformRust
import com.luminaflex.engine.platform.RdpConnectOptions
import com.luminaflex.engine.platform.RustSftpListing
import com.luminaflex.engine.platform.resolveIncomingDirectory
import com.luminaflex.engine.platform.toRemoteDisplay
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.ConnectionEvent
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferProgress
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.FailedProtocolOperation
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.RemoteDirShortcut
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.TransferDirection
import com.luminaflex.engine.protocol.UnavailableProtocolOperation
import com.luminaflex.engine.protocol.UnsupportedProtocolOperation
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.engine.protocol.requireConnected
import com.luminaflex.engine.protocol.unsupportedProtocolOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    override var isConnected: Boolean = false
        private set

    private var sessionJob: Job? = null

    // Mid-session transport failures retry openSession like the VNC engine;
    // exhaustion is reported through connectionEvents instead of crashing.
    private var reconnectAttempts = 0
    private var lastSession: NegotiatedSession? = null
    private val _connectionEvents = MutableSharedFlow<ConnectionEvent>(extraBufferCapacity = 4)

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private var audioEnabled = false
    private var sshTunnel: SshTunnelConfig? = null

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()

    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = emptyFlow()

    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    /** Session lifecycle events (reconnect attempts, unrecoverable failures). */
    override fun observeConnectionEvents(): Flow<ConnectionEvent> = _connectionEvents.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        disconnect().getOrThrow()
        lastSession = session
        reconnectAttempts = 0
        openSession(session)
    }

    private suspend fun openSession(session: NegotiatedSession) {
        val endpoint =
            parseRdpEndpoint(session.hostAddress)
                ?: error("RDP host address missing (expected rdp://host:3389)")
        PlatformRust.rdpConnectConfig(
            RdpConnectOptions(
                host = endpoint.host,
                port = endpoint.port,
                username = session.rdpUsername ?: endpoint.username.orEmpty(),
                password = session.rdpPassword ?: endpoint.password.orEmpty(),
                domain = session.rdpDomain ?: endpoint.domain,
            ),
        )
        sshTunnel = session.sshTunnel
        isConnected = true
        refreshDisplays()
        sessionJob = scope.launch { pumpFrames() }
        if (session.sshTunnel != null) {
            runCatching { openSftp(session.sshTunnel!!) }
                .onFailure { println("WARN [RdpProtocolEngine] SFTP open failed: ${it.message}") }
        }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        sessionJob?.cancel()
        sessionJob = null
        lastSession = null
        reconnectAttempts = 0
        if (isConnected) {
            PlatformRust.rdpDisconnect()
        }
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        sshTunnel = null
        closeSftp()
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        requireConnected("Display selection")
        PlatformRust.rdpSelectDisplay(index)
        refreshDisplays()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        requireConnected("Input")
        when (event) {
            is InputEvent.MouseMove -> {
                pointerX = event.x
                pointerY = event.y
                PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseButton -> {
                val bit =
                    when (event.button) {
                        0 -> 1
                        1 -> 4
                        2 -> 2
                        else -> 1 shl event.button.coerceAtMost(7)
                    }
                buttonMask = if (event.pressed) buttonMask or bit else buttonMask and bit.inv()
                PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseScroll ->
                PlatformRust.rdpSendWheel(pointerX, pointerY, event.deltaX, event.deltaY)
            is InputEvent.Key -> PlatformRust.rdpSendKey(event.keyCode, event.pressed)
            is InputEvent.Text ->
                event.text.forEach { ch ->
                    PlatformRust.rdpSendKey(ch.code, true)
                    PlatformRust.rdpSendKey(ch.code, false)
                }
            is InputEvent.PasteText ->
                event.text.forEach { ch ->
                    PlatformRust.rdpSendKey(ch.code, true)
                    PlatformRust.rdpSendKey(ch.code, false)
                }
            is InputEvent.Touch -> {
                when (event.action) {
                    com.luminaflex.engine.protocol.TouchAction.DOWN,
                    com.luminaflex.engine.protocol.TouchAction.MOVE,
                    -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
                    }
                    com.luminaflex.engine.protocol.TouchAction.UP -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        buttonMask = 0
                        PlatformRust.rdpSendPointer(pointerX, pointerY, 0)
                    }
                    com.luminaflex.engine.protocol.TouchAction.CANCEL -> {
                        buttonMask = 0
                        PlatformRust.rdpSendPointer(pointerX, pointerY, 0)
                    }
                }
            }
            is InputEvent.Stylus -> {
                pointerX = event.x.toInt()
                pointerY = event.y.toInt()
                val pressed =
                    event.action != com.luminaflex.engine.protocol.TouchAction.UP &&
                        event.action != com.luminaflex.engine.protocol.TouchAction.CANCEL
                buttonMask = if (pressed) 1 else 0
                PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
            }
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        requireConnected("Clipboard")
        val text = data.text?.trim().orEmpty()
        val imageBytes = data.imageBytes
        if (text.isEmpty() && (imageBytes == null || imageBytes.isEmpty())) {
            throw FailedProtocolOperation("Clipboard payload is empty")
        }
        when {
            imageBytes != null && imageBytes.isNotEmpty() ->
                PlatformRust.rdpSendClipboardImage(imageBytes, data.imageMimeType)
            text.isNotEmpty() ->
                PlatformRust.rdpSendClipboardText(text)
        }
    }

    override suspend fun sendCurtain(enabled: Boolean): Result<Unit> =
        unsupportedProtocolOperation("Curtain mode is not available over RDP")

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runCatching {
        requireConnected("Remote directory listing")
        when {
            path.isEmpty() ->
                RemoteDirectoryListing(
                    currentPath = "",
                    shortcuts =
                    buildList {
                        add(
                            RemoteDirShortcut(
                                id = "share",
                                label = "My files → Lumina",
                                path = SHARE_ROOT,
                            ),
                        )
                        if (sshTunnel != null) {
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
                val listing = PlatformRust.rdpShareListDirectory(subpath)
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
            path == WINDOWS_ROOT || path.startsWith("$WINDOWS_ROOT/") -> {
                ensureSftpOpen()
                val subpath = path.removePrefix(WINDOWS_ROOT).trimStart('/')
                val listing = PlatformRust.rdpSftpList(subpath.ifEmpty { "." })
                mapSftpListing(listing, prefix = WINDOWS_ROOT)
            }
            else -> {
                val listing = PlatformRust.rdpShareListDirectory(path)
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = runCatching {
        if (request.direction != TransferDirection.UPLOAD) {
            throw UnsupportedProtocolOperation(
                "RDP generic transfer does not support downloads; use downloadRemoteFile",
            )
        }
        requireConnected("File transfer")
        val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
        val bytes =
            if (sshTunnel != null) {
                ensureSftpOpen()
                PlatformRust.rdpSftpUpload(request.path, fileName)
            } else {
                PlatformRust.rdpShareUploadLocal(request.path, fileName)
            }
        FileTransferHandle(id = "rdp-upload-$fileName", totalBytes = bytes)
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = runCatching {
        requireConnected("Remote file download")
        val fileName = remotePath.substringAfterLast('/').substringAfterLast('\\')
        val localPath = "${resolveIncomingDirectory()}/$fileName"
        val bytes =
            when {
                remotePath.startsWith(WINDOWS_ROOT) -> {
                    ensureSftpOpen()
                    val windowsPath = remotePath.removePrefix(WINDOWS_ROOT).trimStart('/')
                    PlatformRust.rdpSftpDownload(windowsPath, localPath)
                }
                remotePath == SHARE_ROOT || remotePath.startsWith("$SHARE_ROOT/") -> {
                    val sharePath = remotePath.removePrefix(SHARE_ROOT).trimStart('/')
                    PlatformRust.rdpShareDownload(sharePath, localPath)
                }
                else -> {
                    throw UnsupportedProtocolOperation(
                        "RDP download path must be a listed share: or windows: path",
                    )
                }
            }
        FileTransferHandle(id = "rdp-download-$remotePath", totalBytes = bytes)
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
        val target =
            resolveRdpUploadTarget(remoteDirectory)
                ?: return unsupportedProtocolOperation(
                    "RDP upload target must be a listed share: or windows: directory",
                )
        if (!isConnected) {
            return Result.failure(
                UnavailableProtocolOperation(
                    "File upload requires an active ${transport.name} connection",
                ),
            )
        }
        return runCatching {
            val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
            val bytes =
                when (target.backend) {
                    RdpUploadBackend.WINDOWS_SFTP -> {
                        ensureSftpOpen()
                        val remotePath =
                            if (target.directory.isBlank()) {
                                fileName
                            } else {
                                "${target.directory.trimEnd('/')}/$fileName"
                            }
                        PlatformRust.rdpSftpUpload(localPath, remotePath)
                    }
                    RdpUploadBackend.SHARE -> {
                        val remotePath =
                            if (target.directory.isBlank()) {
                                fileName
                            } else {
                                "${target.directory.trimEnd('/')}/$fileName"
                            }
                        PlatformRust.rdpShareUploadLocal(localPath, remotePath)
                    }
                }
            FileTransferHandle(id = "rdp-upload-$fileName", totalBytes = bytes)
        }
    }

    override suspend fun startAudio(): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun stopAudio(): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over RDP")

    private fun refreshDisplays() {
        val displays = PlatformRust.rdpListDisplays()
        if (displays.isNotEmpty()) {
            _displays.value = displays.map { it.toRemoteDisplay() }
            val primary = displays.firstOrNull { it.primary } ?: displays.first()
            _metrics.value = _metrics.value.copy(resolution = Resolution(primary.width, primary.height))
            return
        }
        val width = PlatformRust.rdpWidth()
        val height = PlatformRust.rdpHeight()
        val name = PlatformRust.rdpDesktopName()
        _displays.value =
            listOf(
                RemoteDisplay(
                    index = 0,
                    width = width,
                    height = height,
                    name = name.ifBlank { "RDP Desktop" },
                    primary = true,
                ),
            )
        _metrics.value = _metrics.value.copy(resolution = Resolution(width, height))
    }

    private fun openSftp(tunnel: SshTunnelConfig) {
        PlatformRust.rdpSftpOpen(tunnel.toRust())
    }

    private fun closeSftp() {
        if (PlatformRust.rdpSftpIsOpen()) {
            PlatformRust.rdpSftpClose()
        }
    }

    private fun ensureSftpOpen() {
        if (!PlatformRust.rdpSftpIsOpen()) {
            val tunnel = sshTunnel
                ?: throw UnsupportedProtocolOperation("Windows RDP directories require an OpenSSH tunnel")
            openSftp(tunnel)
        }
        check(PlatformRust.rdpSftpIsOpen()) {
            throw FailedProtocolOperation("Windows RDP SFTP session could not be opened")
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
            listing.entries.map { entry ->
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
        )
    }

    private fun mapSftpListing(listing: RustSftpListing, prefix: String): RemoteDirectoryListing {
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
            listing.entries.map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = "$prefix/${entry.path.trimStart('/')}",
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                )
            },
        )
    }

    private suspend fun pumpFrames() {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (scope.isActive && isConnected) {
                PlatformRust.rdpRequestFrame()
                PlatformRust.rdpRequestRemoteClipboard()
                PlatformRust.rdpPollClipboardText()?.let { text ->
                    if (text.isNotBlank()) {
                        _clipboard.tryEmit(ClipboardPayload(text = text))
                    }
                }
                PlatformRust.rdpPollClipboardImage()?.let { png ->
                    if (png.isNotEmpty()) {
                        _clipboard.tryEmit(
                            ClipboardPayload(imageBytes = png, imageMimeType = "image/png"),
                        )
                    }
                }
                if (audioEnabled) {
                    val timestampUs = Clock.System.now().toEpochMilliseconds() * 1_000
                    PlatformRust.rdpPollAudioPcm().forEach { pcm ->
                        if (pcm.isNotEmpty()) {
                            _remoteAudio.tryEmit(
                                AudioFrame(
                                    samples = pcm,
                                    sampleRate = 44_100,
                                    channels = 2,
                                    timestampUs = timestampUs,
                                ),
                            )
                        }
                    }
                }
                val frame = PlatformRust.rdpPoll()
                if (frame != null) {
                    val timestampUs = Clock.System.now().toEpochMilliseconds() * 1_000
                    _videoFrames.tryEmit(frame.copy(timestampUs = timestampUs))
                    frames++
                    val now = Clock.System.now().toEpochMilliseconds()
                    if (now - windowStart >= 1_000) {
                        _metrics.value =
                            _metrics.value.copy(
                                fps = frames.toDouble(),
                                resolution = Resolution(frame.width, frame.height),
                            )
                        frames = 0
                        windowStart = now
                    }
                }
                delay(16)
            }
        } catch (_: CancellationException) {
            // expected on disconnect
        } catch (error: Throwable) {
            isConnected = false
            _metrics.value = _metrics.value.copy(fps = 0.0)
            attemptReconnect(error)
        }
    }

    /**
     * Mirrors the VNC engine's recovery, but never rethrows: budget exhaustion
     * or a failed retry is reported via [ConnectionEvent.UnrecoverableError]
     * so the ViewModel can surface ERROR without an unhandled exception.
     */
    private suspend fun attemptReconnect(cause: Throwable) {
        val session = lastSession ?: run {
            _connectionEvents.tryEmit(ConnectionEvent.UnrecoverableError(cause))
            return
        }
        while (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
            reconnectAttempts++
            _connectionEvents.tryEmit(ConnectionEvent.Reconnecting(reconnectAttempts))
            delay(min(30_000L, 1_000L shl (reconnectAttempts - 1)))
            if (runCatching { openSession(session) }.isSuccess) return
        }
        reconnectAttempts = 0
        _connectionEvents.tryEmit(ConnectionEvent.UnrecoverableError(cause))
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

private fun SshTunnelConfig.toRust() = com.luminaflex.engine.platform.VncSshConfig(
    host = host,
    port = port,
    username = username,
    password = password,
    privateKeyPath = privateKeyPath,
    remoteHost = remoteHost,
    remotePort = remotePort,
)

private const val SHARE_ROOT = "share:"
private const val WINDOWS_ROOT = "windows:"

internal enum class RdpUploadBackend { SHARE, WINDOWS_SFTP }

internal data class RdpUploadTarget(
    val backend: RdpUploadBackend,
    val directory: String,
)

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
                directory = normalized.removePrefix(WINDOWS_ROOT).trimStart('/'),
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
