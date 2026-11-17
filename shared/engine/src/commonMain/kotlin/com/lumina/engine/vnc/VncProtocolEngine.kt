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
import com.lumina.engine.protocol.FileTransferSnapshots
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import com.lumina.engine.protocol.RemoteDesktopSessionBackend
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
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

    @Volatile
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
    @Volatile
    private var nativeSessionOpen = false

    private val _videoFrames = MutableStateFlow<VideoFrame?>(null)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0
    private var vncHostAddress: String? = null

    @Volatile
    private var sshTunnel: SshTunnelConfig? = null
    private var sshSidecarOnly = false
    private var useMacClipboardScripts = true
    private var reconnectAttempts = 0
    private var lastSession: NegotiatedSession? = null

    @Volatile
    private var recoveryGeneration = 0L
    private val appForeground = MutableStateFlow(true)

    // Mid-session transport failures retry openSession like the RDP engine;
    // exhaustion is reported through connectionEvents instead of crashing into
    // the scope's CoroutineExceptionHandler (a println) and freezing the UI.
    private var connectionEventsChannel = Channel<ConnectionEvent>(capacity = Channel.UNLIMITED)
    private var lastRemoteClipImage: ByteArray? = null
    private var pasteModifier = KEY_CONTROL_L
    private var clipboardJob: Job? = null
    private var nativeSessionToken: ULong? = null
    private val sftpOpenMutex = Mutex()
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
        pasteModifier = if (session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
            (session.vncAuthMode == VncAuthMode.AUTO && !session.vncUsername.isNullOrBlank() && !sshSidecarOnly)
        ) KEY_SUPER_L else KEY_CONTROL_L
        useMacClipboardScripts = session.vncAuthMode == VncAuthMode.MACOS_LOGIN ||
            (session.vncAuthMode == VncAuthMode.AUTO && !sshSidecarOnly)
        val address = buildRustVncEndpoint(endpoint)
        val password = session.vncPassword ?: endpoint.password
        val tunnelForVnc = session.sshTunnel?.takeUnless { sshSidecarOnly }
        nativeConnectLock.withLock {
            PlatformRust.vncConnectConfig(
                VncConnectOptions(
                    endpoint = address,
                    password = password,
                    username = session.vncUsername,
                    authMode = session.vncAuthMode.toRust(),
                    sshTunnel = tunnelForVnc?.toRust(),
                    useTls = session.useTls,
                    pinnedFingerprint = session.vncTlsFingerprint.takeIf { session.useTls },
                ),
            )
            nativeSessionToken = PlatformRust.vncSessionToken()
            nativeSessionOpen = true
        }
        remoteCursor.value = null
        buttonMask = 0
        currentCoroutineContext().ensureActive()
        refreshDisplays()
        currentCoroutineContext().ensureActive()
        isConnected = true
        if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
        // A previous pump from an earlier attempt must never race this session.
        sessionJob?.cancel()
        sessionJob = scope.launch { pumpFrames() }
        if (sshTunnel != null) {
            clipboardJob = scope.launch(Dispatchers.IO) {
                while (isActive && isConnected) {
                    delay(1_000)
                    try {
                        pollRemoteClipboardImage()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The file browser or an explicit clipboard operation can retry and show the failure.
                        break
                    }
                }
            }
        }
    }

    override suspend fun disconnect(): Result<Unit> = runSuspendCatching {
        fileTransfers.interruptActive()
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
        _videoFrames.value = null
        remoteCursor.value = null
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        _metrics.value = StreamMetrics()
        vncHostAddress = null
        sshTunnel = null
        sshSidecarOnly = false
        useMacClipboardScripts = true
        // A failed open may already have closed native resources while its pump still owns
        // a delayed or foreground-waiting retry. Retire that owner even when no native close is needed.
        if (!hadSession) return@runSuspendCatching
        withContext(NonCancellable) {
            // Cancellation alone cannot interrupt a synchronous native frame read.
            if (nativeSessionBackend == null) withContext(Dispatchers.IO) { closeOwnedNativeSession() }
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
        val retiringClipboard = clipboardJob
        clipboardJob = null
        retiringClipboard?.cancel()
        if (nativeSessionBackend == null) closeOwnedNativeSession()
        lastRemoteClipImage = null
        nativeSessionBackend?.let { backend ->
            runCatching { backend.close() }
                .onFailure { println("WARN [VncProtocolEngine] native close failed: ${it.message}") }
            nativeSessionOpen = false
            return@withContext
        }
        nativeSessionOpen = false
    }

    private suspend fun closeOwnedNativeSession() = nativeConnectLock.withLock {
        val token = nativeSessionToken ?: return@withLock
        nativeSessionToken = null
        runCatching { PlatformRust.vncDisconnectForSession(token) }
            .onFailure { println("WARN [VncProtocolEngine] session was already retired or could not close") }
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

    override suspend fun selectDisplay(index: Int): Result<Unit> = runSuspendCatching {
        requireConnected("Display selection")
        PlatformRust.vncSelectDisplay(index)
        refreshDisplays()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runSuspendCatching {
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
                sendWheel(event.deltaY, negative = 8, positive = 16)
                sendWheel(event.deltaX, negative = 32, positive = 64)
            }
            is InputEvent.Key -> PlatformRust.vncSendKey(event.keyCode, event.pressed)
            is InputEvent.Text ->
                forEachVncTextKeysym(event.text) { keysym ->
                    PlatformRust.vncSendKey(keysym, true)
                    PlatformRust.vncSendKey(keysym, false)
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
        updateCursorPosition()
    }

    private fun sendWheel(delta: Int, negative: Int, positive: Int) {
        if (delta == 0) return
        val bit = if (delta < 0) negative else positive
        repeat(kotlin.math.abs(delta.coerceIn(-32, 32))) {
            PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask or bit)
            PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runSuspendCatching {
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

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runSuspendCatching {
        requireConnected("Remote directory listing")
        if (sshTunnel == null) {
            throw UnsupportedProtocolOperation("VNC remote directories require an SSH tunnel")
        }
        val listing = withContext(Dispatchers.IO) {
            ensureSftpOpen()
            PlatformRust.vncSftpList(path)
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
        if (sshTunnel ==
            null
        ) {
            return unsupportedProtocolOperation("This file channel needs an update to confirm saved files. Use SSH file transfer.")
        }
        val fileName = runCatching { vncDownloadFileName(remotePath) }.getOrElse { return Result.failure(it) }
        return fileTransfers.blockingTransfer(fileName, TransferDirection.DOWNLOAD) {
            requireConnected("Remote file download")
            ensureSftpOpen()
            PlatformRust.vncSftpDownload(remotePath, "${resolveIncomingDirectory()}/$fileName")
        }
    }

    override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
        if (sshTunnel ==
            null
        ) {
            return unsupportedProtocolOperation("This file channel needs an update to confirm saved files. Use SSH file transfer.")
        }
        val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
        return fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
            requireConnected("File upload")
            ensureSftpOpen()
            val remotePath = if (remoteDirectory.isBlank()) fileName else "${remoteDirectory.trimEnd('/')}/$fileName"
            PlatformRust.vncSftpUpload(localPath, remotePath)
        }
    }

    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Audio is not available over VNC")

    private fun openSftp(tunnel: SshTunnelConfig) {
        PlatformRust.vncSftpOpen(tunnel.toRust())
    }

    private suspend fun openSftpIfConfigured() = sftpOpenMutex.withLock {
        if (!PlatformRust.vncSftpIsOpen()) sshTunnel?.let { openSftp(it) }
    }


    private suspend fun ensureSftpOpen() {
        openSftpIfConfigured()
        check(PlatformRust.vncSftpIsOpen()) {
            throw FailedProtocolOperation("VNC SFTP session could not be opened")
        }
    }

    private suspend fun pollRemoteClipboardImage() {
        openSftpIfConfigured()
        currentCoroutineContext().ensureActive()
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
        if (size <= 0 || size.toLong() > maxBytes) {
            lastRemoteClipImage = null
            return
        }
        currentCoroutineContext().ensureActive()
        val bytes = PlatformRust.vncSftpReadBytes(remotePath, maxBytes) ?: return
        if (bytes.isEmpty() || bytes.contentEquals(lastRemoteClipImage)) return
        currentCoroutineContext().ensureActive()
        lastRemoteClipImage = bytes
        _clipboard.tryEmit(ClipboardPayload(imageBytes = bytes, imageMimeType = "image/png"))
    }

    private suspend fun pasteViaClipboard(text: String) {
        if (text.isEmpty()) return
        PlatformRust.vncSendClipboard(text)
        // Screens-style paste: clipboard sync + Cmd+V (macOS targets) / Ctrl+V (others).
        val modifier = pasteModifier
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
                if (text.isNotEmpty()) {
                    _clipboard.tryEmit(ClipboardPayload(text = text))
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
                    _videoFrames.value = frame.copy(timestampUs = timestampUs)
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
                if (backend == null) updateCursorImage()
                if (backend != null) delay(16) else kotlinx.coroutines.yield()
            }
        } catch (_: CancellationException) {
            // expected on disconnect
        } catch (error: Throwable) {
            isConnected = false
            _metrics.value = _metrics.value.copy(fps = 0.0)
            attemptReconnect(error)
        }
    }

    private fun updateCursorImage() {
        val next = PlatformRust.vncCursorRgba() ?: return
        if (next.width <= 0 || next.height <= 0 || next.rgba.isEmpty()) {
            remoteCursor.value = null
        } else {
            val shape = RemoteCursorShape(next.width, next.height, next.hotspotX, next.hotspotY, next.rgba)
            remoteCursor.value = RemoteCursor(0, true, 0f, 0f, shape)
            updateCursorPosition()
        }
    }

    private fun updateCursorPosition() {
        val cursor = remoteCursor.value ?: return
        val frame = _videoFrames.value ?: return
        remoteCursor.value = cursor.copy(
            x = pointerX.toFloat() / frame.width.coerceAtLeast(1),
            y = pointerY.toFloat() / frame.height.coerceAtLeast(1),
        )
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
        private val nativeConnectLock = Mutex()
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val KEY_CONTROL_L = 0xFFE3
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
