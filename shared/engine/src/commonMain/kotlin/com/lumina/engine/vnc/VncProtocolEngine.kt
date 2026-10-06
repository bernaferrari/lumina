package com.lumina.engine.vnc

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VncAuthMode
import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.RustVncDisplay
import com.lumina.engine.platform.VncConnectOptions
import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.platform.toRemoteDisplay
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.FailedProtocolOperation
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDesktopSessionBackend
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.UnsupportedProtocolOperation
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.protocol.requireConnected
import com.lumina.engine.protocol.unsupportedProtocolOperation
import kotlin.math.min
import kotlin.time.Clock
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private var nativeSessionBackend: RemoteDesktopSessionBackend? = null

    internal constructor(scope: CoroutineScope, nativeSessionBackend: RemoteDesktopSessionBackend) : this(scope = scope) {
        this.nativeSessionBackend = nativeSessionBackend
    }

    /**
     * True between a successful [PlatformRust.vncConnectConfig] and the matching teardown in
     * [disconnect]. Distinct from [isConnected] (which is set only after a full open) so a
     * half-open session is still torn down while [disconnect] stays idempotent for callers.
     */
    private var nativeSessionOpen = false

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
    private var recoveryGeneration = 0L
    private val appForeground = MutableStateFlow(true)


    // Mid-session transport failures retry openSession like the RDP engine;
    // exhaustion is reported through connectionEvents instead of crashing into
    // the scope's CoroutineExceptionHandler (a println) and freezing the UI.
    private var connectionEventsChannel = Channel<ConnectionEvent>(capacity = Channel.UNLIMITED)
    private var lastRemoteClipImageSize = 0
    private var clipImagePolls = 0

    override fun setAppForeground(foreground: Boolean) {
        appForeground.value = foreground
    }

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()

    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = fileChannel.progress

    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()

    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()

    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    /** Session lifecycle events (reconnect attempts, unrecoverable failures). */
    override fun observeConnectionEvents(): Flow<ConnectionEvent> = connectionEventsChannel.receiveAsFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runSuspendCatching {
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
        nativeSessionBackend?.let { backend ->
            backend.open(session)
            nativeSessionOpen = true
            currentCoroutineContext().ensureActive()
            isConnected = true
            if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
            sessionJob?.cancel()
            sessionJob = scope.launch { pumpFrames() }
            return@withContext
        }
        val endpoint =
            parseVncEndpoint(session.hostAddress)
                ?: error("VNC host address missing (expected vnc://host:5900 or host:5900)")
        vncHostAddress = session.hostAddress
        sshTunnel = session.sshTunnel
        sshSidecarOnly = session.sshTunnel?.sidecarOnly == true
        useMacClipboardScripts = session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
            (session.vncAuthMode == VncAuthMode.AUTO && !sshSidecarOnly)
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
        nativeSessionOpen = true
        currentCoroutineContext().ensureActive()
        refreshDisplays()
        if (session.sshTunnel != null) {
            runCatching { openSftp(session.sshTunnel!!) }
                .onFailure { println("WARN [VncProtocolEngine] SFTP open failed: ${it.message}") }
        } else {
            runSuspendCatching { fileChannel.open(vncHostAddress, fileChannelCredential) }
                .onFailure { println("WARN [VncProtocolEngine] File channel open failed: ${it.message}") }
        }
        // Connected only once the native session, displays, and file transport
        // are fully open, so the pump never observes a half-open session.
        currentCoroutineContext().ensureActive()
        isConnected = true
        if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
        // A previous pump from an earlier attempt must never race this session.
        sessionJob?.cancel()
        sessionJob = scope.launch { pumpFrames() }
    }

    override suspend fun disconnect(): Result<Unit> = runSuspendCatching {
        val hadSession = lastSession != null || sessionJob != null || nativeSessionOpen || isConnected
        recoveryGeneration++
        lastSession = null
        reconnectAttempts = 0
        val retiringJob = sessionJob
        sessionJob = null
        retiringJob?.cancel()
        // Observable/session state is cleared FIRST so racing pumps observe a
        // disconnected engine while the native teardown below runs.
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        _metrics.value = StreamMetrics()
        vncHostAddress = null
        fileChannelCredential = null
        sshTunnel = null
        sshSidecarOnly = false
        useMacClipboardScripts = true
        // A failed open may already have closed native resources while its pump still owns
        // a delayed or foreground-waiting retry. Retire that owner even when no native close is needed.
        if (!hadSession) return@runSuspendCatching
        withContext(NonCancellable) {
            retiringJob?.join()
            if (nativeSessionOpen) teardownNativeSession()
            closeConnectionEvents()
        }
    }

    /**
     * Native half of teardown, isolated so [attemptReconnect] can reuse it before reopening.
     * Runs non-cancellable so a cancelled caller still completes native cleanup; individual
     * native failures are logged and never abort the remaining teardown steps.
     */
    private suspend fun teardownNativeSession() = withContext(NonCancellable + Dispatchers.IO) {
        nativeSessionBackend?.let { backend ->
            runCatching { backend.close() }
                .onFailure { println("WARN [VncProtocolEngine] native close failed: ${it.message}") }
            nativeSessionOpen = false
            return@withContext
        }
        runCatching { PlatformRust.vncDisconnect() }
            .onFailure { println("WARN [VncProtocolEngine] vncDisconnect failed: ${it.message}") }
        runCatching { closeSftp() }
            .onFailure { println("WARN [VncProtocolEngine] SFTP close failed: ${it.message}") }
        runCatching { fileChannel.close() }
            .onFailure { println("WARN [VncProtocolEngine] File channel close failed: ${it.message}") }
        nativeSessionOpen = false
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
                    com.lumina.engine.protocol.TouchAction.DOWN,
                    com.lumina.engine.protocol.TouchAction.MOVE,
                    -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
                    }
                    com.lumina.engine.protocol.TouchAction.UP -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
                    }
                    com.lumina.engine.protocol.TouchAction.CANCEL -> {
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
                    }
                }
            }
            is InputEvent.Stylus -> {
                pointerX = event.x.toInt()
                pointerY = event.y.toInt()
                val pressed =
                    event.action != com.lumina.engine.protocol.TouchAction.UP &&
                        event.action != com.lumina.engine.protocol.TouchAction.CANCEL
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

    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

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

    private fun pollNativeFrame(): VideoFrame? {
        PlatformRust.vncRequestFrame()
        return PlatformRust.vncPoll(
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
    }

    private suspend fun pumpFrames() {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (scope.isActive && isConnected) {
                val backend = nativeSessionBackend
                val frame = if (backend == null) pollNativeFrame() else backend.poll()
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
                if (nativeSessionBackend == null && ++clipImagePolls % 30 == 0) {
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
    private suspend fun awaitRecoveryForeground(session: NegotiatedSession, generation: Long): Boolean {
        appForeground.first { it }
        currentCoroutineContext().ensureActive()
        return recoveryGeneration == generation && lastSession === session
    }

    private suspend fun attemptReconnect(cause: Throwable) {
        val session = lastSession ?: return
        val generation = recoveryGeneration
        while (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
            if (!awaitRecoveryForeground(session, generation)) return
            val nextAttempt = reconnectAttempts + 1
            connectionEventsChannel.trySend(ConnectionEvent.Reconnecting(nextAttempt))
            delay(min(30_000L, 1_000L shl (nextAttempt - 1)))
            if (!awaitRecoveryForeground(session, generation)) return
            // Native cleanup may suspend. Admission inside openSession checks visibility and
            // ownership again before spending a retry or contacting the host.
            teardownNativeSession()
            if (runSuspendCatching { openSession(session, recoveryOwner = generation) }.isSuccess) return
        }
        if (!awaitRecoveryForeground(session, generation)) return
        reconnectAttempts = 0
        connectionEventsChannel.trySend(ConnectionEvent.UnrecoverableError(cause))
    }

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val KEY_SUPER_L = 0xFFEB
        private const val KEY_V = 0x0076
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

private fun SshTunnelConfig.toRust() = com.lumina.engine.platform.VncSshConfig(
    host = host,
    port = port,
    username = username,
    password = password,
    privateKeyPath = privateKeyPath,
    remoteHost = remoteHost,
    remotePort = remotePort,
)
