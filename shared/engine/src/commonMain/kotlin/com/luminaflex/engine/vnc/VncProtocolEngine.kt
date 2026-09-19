package com.luminaflex.engine.vnc

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.SshTunnelConfig
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.engine.platform.PlatformRust
import com.luminaflex.engine.platform.RustVncDisplay
import com.luminaflex.engine.platform.VncConnectOptions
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
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.TransferDirection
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.time.Clock

/** RFB 3.8 viewer — Rust [lumina-vnc] TCP/SSH client on every platform. */
class VncProtocolEngine(
    private val fileChannel: VncFileChannel = VncFileChannel(),
    /**
     * Outer scope used to run the frame/session pump. The engine does NOT own this scope; it
     * launches a cancellable child ([sessionJob]) and cancels that child in [disconnect], so the
     * scope survives disconnect and can be reused for reconnect. The previous self-managed
     * `CoroutineScope(SupervisorJob())` was never torn down and leaked.
     */
    private val scope: CoroutineScope,
) : ProtocolEngine {
    override val transport: TransportType = TransportType.VNC
    override var isConnected: Boolean = false
        private set

    private var sessionJob: Job? = null

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0
    private var vncHostAddress: String? = null
    private var fileChannelCredential: String? = null
    private var sshTunnel: SshTunnelConfig? = null
    private var sshSidecarOnly = false
    private var useMacClipboardScripts = true
    private var reconnectAttempts = 0
    private var lastSession: NegotiatedSession? = null

    // Mid-session transport failures retry openSession like the RDP engine;
    // exhaustion is reported through connectionEvents instead of crashing into
    // the scope's CoroutineExceptionHandler (a println) and freezing the UI.
    private val _connectionEvents = MutableSharedFlow<ConnectionEvent>(extraBufferCapacity = 4)
    private var lastRemoteClipImageSize = 0
    private var clipImagePolls = 0
    private var curtainDisplaySleep = false

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()

    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = fileChannel.progress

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
            parseVncEndpoint(session.hostAddress)
                ?: error("VNC host address missing (expected vnc://host:5900 or host:5900)")
        vncHostAddress = session.hostAddress
        sshTunnel = session.sshTunnel
        sshSidecarOnly = session.sshTunnel?.sidecarOnly == true
        useMacClipboardScripts = session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
            (session.vncAuthMode == VncAuthMode.AUTO && !sshSidecarOnly)
        curtainDisplaySleep = session.curtainDisplaySleep
        val address = buildRustVncEndpoint(endpoint)
        val password = session.vncPassword ?: endpoint.password
        fileChannelCredential = password
        val tunnelForVnc = session.sshTunnel?.takeUnless { sshSidecarOnly }
        PlatformRust.vncConnectConfig(
            VncConnectOptions(
                endpoint = address,
                password = password,
                username = session.vncUsername,
                authMode = session.vncAuthMode.toRust(),
                sshTunnel = tunnelForVnc?.toRust(),
                useTls = session.useTls,
            ),
        )
        isConnected = true
        refreshDisplays()
        sessionJob = scope.launch { pumpFrames() }
        if (session.sshTunnel != null) {
            runCatching { openSftp(session.sshTunnel!!) }
                .onFailure { println("WARN [VncProtocolEngine] SFTP open failed: ${it.message}") }
        } else {
            runCatching { fileChannel.open(vncHostAddress, fileChannelCredential) }
                .onFailure { println("WARN [VncProtocolEngine] File channel open failed: ${it.message}") }
        }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        sessionJob?.cancel()
        sessionJob = null
        if (isConnected) {
            PlatformRust.vncDisconnect()
        }
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        vncHostAddress = null
        fileChannelCredential = null
        sshTunnel = null
        sshSidecarOnly = false
        useMacClipboardScripts = true
        closeSftp()
        fileChannel.close()
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        requireConnected("Display selection")
        PlatformRust.vncSelectDisplay(index)
        refreshDisplays()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        requireConnected("Input")
        when (event) {
            is InputEvent.MouseMove -> {
                pointerX = event.x
                pointerY = event.y
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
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
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseScroll -> {
                val scrollBit = if (event.deltaY < 0) 8 else 16
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask or scrollBit)
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.Key -> PlatformRust.vncSendKey(event.keyCode, event.pressed)
            is InputEvent.Text ->
                event.text.forEach { ch ->
                    PlatformRust.vncSendKey(ch.code, true)
                    PlatformRust.vncSendKey(ch.code, false)
                }
            is InputEvent.PasteText -> pasteViaClipboard(event.text)
            is InputEvent.Touch -> {
                when (event.action) {
                    com.luminaflex.engine.protocol.TouchAction.DOWN,
                    com.luminaflex.engine.protocol.TouchAction.MOVE,
                    -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
                    }
                    com.luminaflex.engine.protocol.TouchAction.UP -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
                    }
                    com.luminaflex.engine.protocol.TouchAction.CANCEL -> {
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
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
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        requireConnected("Clipboard")
        val text = data.text?.trim().orEmpty()
        if (text.isEmpty() && !data.hasImage) {
            throw FailedProtocolOperation("Clipboard payload is empty")
        }
        if (text.isNotEmpty()) {
            PlatformRust.vncSendClipboard(text)
        }
        val imageBytes = data.imageBytes
        if (imageBytes != null && imageBytes.isNotEmpty()) {
            val sentNatively =
                runCatching {
                    PlatformRust.vncSendClipboardImage(imageBytes, data.imageMimeType)
                }.isSuccess
            if (!sentNatively) {
                openSftpIfConfigured()
            }
            if (!sentNatively && PlatformRust.vncSftpIsOpen()) {
                val ext =
                    when {
                        data.imageMimeType?.contains("png", ignoreCase = true) == true -> "png"
                        data.imageMimeType?.contains("jpeg", ignoreCase = true) == true ||
                            data.imageMimeType?.contains("jpg", ignoreCase = true) == true -> "jpg"
                        else -> "png"
                    }
                val remotePath =
                    if (useMacClipboardScripts) {
                        "/tmp/lumina-clipboard-${Clock.System.now().toEpochMilliseconds()}.$ext"
                    } else {
                        "C:/Windows/Temp/lumina-clipboard-${Clock.System.now().toEpochMilliseconds()}.$ext"
                    }
                PlatformRust.vncSftpUploadBytes(imageBytes, remotePath)
                val script =
                    if (useMacClipboardScripts) {
                        VncSshClipboardImage.sendScript(remotePath, ext)
                    } else {
                        VncWindowsClipboardImage.sendScript(remotePath)
                    }
                PlatformRust.vncSshExec(script)
            } else if (!sentNatively) {
                error(
                    "VNC image clipboard requires Extended Clipboard (macOS Screen Sharing / TightVNC) " +
                        "or an SSH tunnel with SFTP",
                )
            }
        }
    }

    override suspend fun sendCurtain(enabled: Boolean): Result<Unit> = runCatching {
        requireConnected("Curtain")
        if (sshTunnel == null) {
            throw UnsupportedProtocolOperation("VNC privacy curtain requires an SSH tunnel")
        }
        val tunnel = sshTunnel!!
        if (!PlatformRust.vncSftpIsOpen()) {
            openSftp(tunnel)
        }
        val result =
            PlatformRust.vncSshExec(
                VncSshCurtain.script(enabled = enabled, displaySleep = curtainDisplaySleep),
            )
        if (result.exitCode != 0) {
            throw FailedProtocolOperation(
                result.output.ifBlank {
                    if (enabled) {
                        "Failed to enable privacy curtain on remote Mac"
                    } else {
                        VncSshCurtain.RESTORE_NOTE
                    }
                },
            )
        }
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runCatching {
        requireConnected("Remote directory listing")
        if (sshTunnel == null) {
            throw UnsupportedProtocolOperation("VNC remote directories require an SSH tunnel")
        }
        ensureSftpOpen()
        val listing = PlatformRust.vncSftpList(path)
        RemoteDirectoryListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDirectory,
                    sizeBytes = entry.sizeBytes,
                )
            },
        )
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = runCatching {
        requireConnected("File transfer")
        if (sshTunnel != null) {
            if (request.direction != TransferDirection.UPLOAD) {
                throw UnsupportedProtocolOperation(
                    "VNC SSH transfer does not support generic downloads; use downloadRemoteFile",
                )
            }
            val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
            val remotePath = fileName
            val bytes = PlatformRust.vncSftpUpload(request.path, remotePath)
            return@runCatching FileTransferHandle(id = "sftp-upload-$remotePath", totalBytes = bytes)
        }
        if (!fileChannel.isOpen()) {
            fileChannel.open(vncHostAddress, fileChannelCredential)
        }
        check(fileChannel.isOpen()) {
            throw FailedProtocolOperation(
                "File transfer requires a Lumina QUIC service on the same host (port $LUMINA_DEFAULT_PORT).",
            )
        }
        val id = fileChannel.startTransfer(request.path, request.direction)
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = runCatching {
        requireConnected("Remote file download")
        if (sshTunnel != null) {
            val fileName = remotePath.substringAfterLast('/')
            val localPath = "${resolveIncomingDirectory()}/$fileName"
            val bytes = PlatformRust.vncSftpDownload(remotePath, localPath)
            return@runCatching FileTransferHandle(id = "sftp-download-$remotePath", totalBytes = bytes)
        }
        if (!fileChannel.isOpen()) {
            fileChannel.open(vncHostAddress, fileChannelCredential)
        }
        check(fileChannel.isOpen()) {
            throw FailedProtocolOperation(
                "File download requires a Lumina QUIC service on the same host (port $LUMINA_DEFAULT_PORT).",
            )
        }
        val id = fileChannel.requestDownload(remotePath)
        FileTransferHandle(id = id, totalBytes = 0)
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> = runCatching {
        if (sshTunnel == null && remoteDirectory.isNotBlank()) {
            throw UnsupportedProtocolOperation(
                "VNC file-channel uploads cannot select a remote directory",
            )
        }
        requireConnected("File upload")
        if (sshTunnel != null) {
            ensureSftpOpen()
            val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
            val remotePath =
                if (remoteDirectory.isBlank()) {
                    fileName
                } else {
                    "${remoteDirectory.trimEnd('/')}/$fileName"
                }
            val bytes = PlatformRust.vncSftpUpload(localPath, remotePath)
            FileTransferHandle(id = "sftp-upload-$remotePath", totalBytes = bytes)
        } else {
            requestFileTransfer(
                FileTransferRequest(localPath, TransferDirection.UPLOAD),
            ).getOrThrow()
        }
    }

    override suspend fun startAudio(): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun stopAudio(): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> =
        unsupportedProtocolOperation("Audio is not available over VNC")

    private fun openSftp(tunnel: SshTunnelConfig) {
        PlatformRust.vncSftpOpen(tunnel.toRust())
    }

    private fun openSftpIfConfigured() {
        if (PlatformRust.vncSftpIsOpen()) return
        sshTunnel?.let { openSftp(it) }
    }

    private fun closeSftp() {
        if (PlatformRust.vncSftpIsOpen()) {
            PlatformRust.vncSftpClose()
        }
    }

    private fun ensureSftpOpen() {
        if (!PlatformRust.vncSftpIsOpen()) {
            val tunnel = sshTunnel
                ?: throw UnsupportedProtocolOperation("VNC SFTP operations require an SSH tunnel")
            openSftp(tunnel)
        }
        check(PlatformRust.vncSftpIsOpen()) {
            throw FailedProtocolOperation("VNC SFTP session could not be opened")
        }
    }

    private fun pollRemoteClipboardImage() {
        openSftpIfConfigured()
        if (!PlatformRust.vncSftpIsOpen()) return
        val exportScript =
            if (useMacClipboardScripts) {
                VncSshClipboardImage.exportToRemoteScript
            } else {
                VncWindowsClipboardImage.exportToRemoteScript
            }
        val remotePath =
            if (useMacClipboardScripts) {
                VncSshClipboardImage.REMOTE_CLIP_PATH
            } else {
                VncWindowsClipboardImage.REMOTE_CLIP_PATH
            }
        val maxBytes =
            if (useMacClipboardScripts) {
                VncSshClipboardImage.MAX_BYTES
            } else {
                VncWindowsClipboardImage.MAX_BYTES
            }
        val sizeText = PlatformRust.vncSshExec(exportScript).output.trim()
        val size = sizeText.toIntOrNull() ?: 0
        if (size <= 0 || size == lastRemoteClipImageSize) return
        val bytes = PlatformRust.vncSftpReadBytes(remotePath, maxBytes) ?: return
        if (bytes.isEmpty()) return
        lastRemoteClipImageSize = size
        _clipboard.tryEmit(ClipboardPayload(imageBytes = bytes, imageMimeType = "image/png"))
    }

    private suspend fun pasteViaClipboard(text: String) {
        if (text.isBlank()) return
        PlatformRust.vncSendClipboard(text)
        // Screens-style paste: clipboard sync + Cmd+V (macOS targets) / Ctrl+V (others).
        val modifier = KEY_SUPER_L
        PlatformRust.vncSendKey(modifier, true)
        PlatformRust.vncSendKey(KEY_V, true)
        PlatformRust.vncSendKey(KEY_V, false)
        PlatformRust.vncSendKey(modifier, false)
    }

    private fun refreshDisplays() {
        val displays: List<RustVncDisplay> = PlatformRust.vncListDisplays()
        if (displays.isNotEmpty()) {
            _displays.value = displays.map { it.toRemoteDisplay() }
            val primary = displays.firstOrNull { it.primary } ?: displays.first()
            _metrics.value =
                _metrics.value.copy(
                    resolution = Resolution(primary.width, primary.height),
                )
            return
        }
        val width = PlatformRust.vncWidth()
        val height = PlatformRust.vncHeight()
        val name = PlatformRust.vncDesktopName()
        _displays.value =
            listOf(
                RemoteDisplay(
                    index = 0,
                    width = width,
                    height = height,
                    name = name.ifBlank { "VNC Display" },
                    primary = true,
                ),
            )
        _metrics.value = _metrics.value.copy(resolution = Resolution(width, height))
    }

    private suspend fun pumpFrames() {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (scope.isActive && isConnected) {
                PlatformRust.vncRequestFrame()
                val frame =
                    PlatformRust.vncPoll(
                        onClipboard = { text ->
                            val trimmed = text.trim()
                            if (trimmed.isNotEmpty()) {
                                _clipboard.tryEmit(ClipboardPayload(text = trimmed))
                            }
                        },
                        onClipboardImage = { png ->
                            if (png.isNotEmpty()) {
                                _clipboard.tryEmit(
                                    ClipboardPayload(imageBytes = png, imageMimeType = "image/png"),
                                )
                            }
                        },
                    )
                if (frame != null) {
                    val timestampUs = Clock.System.now().toEpochMilliseconds() * 1_000
                    val composited = blendVncCursor(frame, pointerX, pointerY)
                    _videoFrames.tryEmit(composited.copy(timestampUs = timestampUs))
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
                if (++clipImagePolls % 30 == 0) {
                    pollRemoteClipboardImage()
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
     * Mirrors the RDP engine's recovery, but never rethrows: budget exhaustion,
     * a missing session, or a failed retry is reported via
     * [ConnectionEvent.UnrecoverableError] so the ViewModel can surface ERROR
     * without an unhandled exception being swallowed by the scope handler.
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

private fun blendChannel(source: Byte, destination: Byte, alpha: Int, inverseAlpha: Int): Byte {
    val blended = ((source.toInt() and 0xFF) * alpha + (destination.toInt() and 0xFF) * inverseAlpha) / 255
    return blended.toByte()
}

private fun blendVncCursor(frame: VideoFrame, pointerX: Int, pointerY: Int): VideoFrame {
    val cursor = PlatformRust.vncCursorRgba() ?: return frame
    if (cursor.width <= 0 || cursor.height <= 0 || cursor.rgba.isEmpty()) return frame
    val destX = pointerX - cursor.hotspotX
    val destY = pointerY - cursor.hotspotY
    val pixels = frame.data.copyOf()
    val frameStride = frame.width * 4
    val cursorStride = cursor.width * 4
    for (cy in 0 until cursor.height) {
        val fy = destY + cy
        if (fy !in 0 until frame.height) continue
        for (cx in 0 until cursor.width) {
            val fx = destX + cx
            if (fx !in 0 until frame.width) continue
            val src = cy * cursorStride + cx * 4
            val alpha = cursor.rgba[src + 3].toInt() and 0xFF
            if (alpha == 0) continue
            val dst = fy * frameStride + fx * 4
            if (alpha == 255) {
                pixels[dst] = cursor.rgba[src]
                pixels[dst + 1] = cursor.rgba[src + 1]
                pixels[dst + 2] = cursor.rgba[src + 2]
                pixels[dst + 3] = 255.toByte()
            } else {
                val inv = 255 - alpha
                pixels[dst] = blendChannel(cursor.rgba[src], pixels[dst], alpha, inv)
                pixels[dst + 1] = blendChannel(cursor.rgba[src + 1], pixels[dst + 1], alpha, inv)
                pixels[dst + 2] = blendChannel(cursor.rgba[src + 2], pixels[dst + 2], alpha, inv)
                pixels[dst + 3] = 255.toByte()
            }
        }
    }
    return frame.copy(data = pixels)
}

private fun SshTunnelConfig.toRust() = com.luminaflex.engine.platform.VncSshConfig(
    host = host,
    port = port,
    username = username,
    password = password,
    privateKeyPath = privateKeyPath,
    remoteHost = remoteHost,
    remotePort = remotePort,
)
