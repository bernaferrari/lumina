package com.lumina.engine.rdp

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.RdpConnectOptions
import com.lumina.engine.platform.RustSftpListing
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

    @Volatile
    override var isConnected: Boolean = false
        private set

    private var sessionJob: Job? = null
    private var nativeSessionBackend: RemoteDesktopSessionBackend? = null

    internal constructor(scope: CoroutineScope, nativeSessionBackend: RemoteDesktopSessionBackend) : this(scope = scope) {
        this.nativeSessionBackend = nativeSessionBackend
    }

    /**
     * True between a successful [PlatformRust.rdpConnectConfig] and the matching teardown in
     * [disconnect]. Distinct from [isConnected] (which is set only after a full open) so a
     * half-open session is still torn down while [disconnect] stays idempotent for callers.
     */
    @Volatile
    private var nativeSessionOpen = false
    @Volatile
    private var nativeToken: ULong? = null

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
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private var audioEnabled = false

    @Volatile
    private var sshTunnel: SshTunnelConfig? = null

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0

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
            parseRdpEndpoint(session.hostAddress)
                ?: error("RDP host address missing (expected rdp://host:3389)")
        val attempt = recoveryGeneration
        nativeOwner.withLock {
            currentCoroutineContext().ensureActive()
            if (attempt != recoveryGeneration) throw CancellationException("RDP attempt retired")
            val owner = checkNotNull(currentCoroutineContext()[Job])
            check(pendingNativeConnect.compareAndSet(null, owner))
            val token = try {
                currentCoroutineContext().ensureActive()
                if (attempt != recoveryGeneration) throw CancellationException("RDP attempt retired")
                PlatformRust.rdpConnectConfig(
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
            try {
                currentCoroutineContext().ensureActive()
                if (attempt != recoveryGeneration) throw CancellationException("RDP attempt retired")
                refreshDisplays()
                currentCoroutineContext().ensureActive()
                nativeToken = token
                nativeSessionOpen = true
                sshTunnel = session.sshTunnel
            } catch (error: Throwable) {
                runCatching { PlatformRust.rdpDisconnectForSession(token) }
                throw error
            }
        }
        isConnected = true
        if (recoveryOwner != null) connectionEventsChannel.trySend(ConnectionEvent.Reconnected)
        // A previous pump from an earlier attempt must never race this session.
        sessionJob?.cancel()
        sessionJob = scope.launch { pumpFrames() }
    }

    override suspend fun disconnect(): Result<Unit> = runSuspendCatching {
        fileTransfers.interruptActive()
        val hadSession = lastSession != null || sessionJob != null || nativeSessionOpen || isConnected
        recoveryGeneration++
        pendingNativeConnect.value?.cancel()
        lastSession = null
        reconnectAttempts = 0
        val retiringJob = sessionJob
        sessionJob = null
        retiringJob?.cancel()
        // Observable/session state is cleared FIRST so racing pumps observe a
        // disconnected engine while the native teardown below runs.
        isConnected = false
        _videoFrames.value = null
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        _metrics.value = StreamMetrics()
        sshTunnel = null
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
                .onFailure { println("WARN [RdpProtocolEngine] native close failed: ${it.message}") }
            nativeSessionOpen = false
            return@withContext
        }
        nativeOwner.withLock {
            val token = nativeToken
            nativeToken = null
            nativeSessionOpen = false
            if (token != null) runCatching { PlatformRust.rdpDisconnectForSession(token) }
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

    private suspend fun <T> withOwnedNativeCall(block: () -> T): T = withContext(Dispatchers.IO) {
        nativeOwner.withLock {
            val token = nativeToken
            if (token == null || runCatching { PlatformRust.rdpSessionToken() }.getOrNull() != token) {
                throw UnavailableProtocolOperation("The RDP session was replaced")
            }
            block()
        }
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runSuspendCatching {
        requireConnected("Display selection")
        withOwnedNativeCall {
            PlatformRust.rdpSelectDisplay(index)
            refreshDisplays()
        }
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runSuspendCatching {
        requireConnected("Input")
        withOwnedNativeCall {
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
                is InputEvent.Key -> {
                    rdpScanCode(event.keyCode)?.let { PlatformRust.rdpSendKey(it, event.pressed) }
                }
                is InputEvent.Text -> PlatformRust.rdpSendText(event.text)
                is InputEvent.PasteText -> pasteViaClipboard(event.text)
                is InputEvent.Touch -> {
                    when (event.action) {
                        com.lumina.engine.protocol.TouchAction.DOWN,
                        com.lumina.engine.protocol.TouchAction.MOVE,
                        -> {
                            pointerX = event.x.toInt()
                            pointerY = event.y.toInt()
                            PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
                        }
                        com.lumina.engine.protocol.TouchAction.UP -> {
                            pointerX = event.x.toInt()
                            pointerY = event.y.toInt()
                            buttonMask = 0
                            PlatformRust.rdpSendPointer(pointerX, pointerY, 0)
                        }
                        com.lumina.engine.protocol.TouchAction.CANCEL -> {
                            buttonMask = 0
                            PlatformRust.rdpSendPointer(pointerX, pointerY, 0)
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
                    PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
                }
            }
        }
    }

    private fun pasteViaClipboard(text: String) {
        val controlScancode = 0x1D
        val vScancode = 0x2F
        PlatformRust.rdpSendClipboardText(text)
        PlatformRust.rdpSendKey(controlScancode, true)
        try {
            PlatformRust.rdpSendKey(vScancode, true)
            PlatformRust.rdpSendKey(vScancode, false)
        } finally {
            PlatformRust.rdpSendKey(controlScancode, false)
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runSuspendCatching {
        requireConnected("Clipboard")
        val text = data.text?.trim().orEmpty()
        val imageBytes = data.imageBytes
        if (text.isEmpty() && (imageBytes == null || imageBytes.isEmpty())) {
            throw FailedProtocolOperation("Clipboard payload is empty")
        }
        withOwnedNativeCall {
            when {
                imageBytes != null && imageBytes.isNotEmpty() ->
                    PlatformRust.rdpSendClipboardImage(imageBytes, data.imageMimeType)
                text.isNotEmpty() ->
                    PlatformRust.rdpSendClipboardText(text)
                else -> Unit
            }
        }
    }

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> = runSuspendCatching {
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
                                label = "This device → LuminaShare",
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
                val listing = withContext(Dispatchers.IO) { PlatformRust.rdpShareListDirectory(subpath) }
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
            path == WINDOWS_ROOT || path.startsWith("$WINDOWS_ROOT/") -> {
                val subpath = path.removePrefix(WINDOWS_ROOT).removePrefix("/")
                val listing = withContext(Dispatchers.IO) {
                    val owner = ensureSftpOpen()
                    PlatformRust.rdpSftpListOwned(owner, subpath.ifEmpty { "." })
                }
                mapSftpListing(listing, prefix = WINDOWS_ROOT)
            }
            else -> {
                val listing = withContext(Dispatchers.IO) { PlatformRust.rdpShareListDirectory(path) }
                mapShareListing(listing, prefix = SHARE_ROOT)
            }
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> = runSuspendCatching {
        if (request.direction != TransferDirection.UPLOAD) {
            throw UnsupportedProtocolOperation(
                "RDP generic transfer does not support downloads; use downloadRemoteFile",
            )
        }
        requireConnected("File transfer")
        val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
        fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
            if (sshTunnel != null) {
                val owner = ensureSftpOpen()
                withContext(Dispatchers.IO) { PlatformRust.rdpSftpUploadOwned(owner, request.path, fileName) }
            } else {
                PlatformRust.rdpShareUploadLocal(request.path, fileName)
            }
        }.getOrThrow()
    }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> = runSuspendCatching {
        requireConnected("Remote file download")
        val fileName = remotePath.substringAfterLast('/').substringAfterLast('\\')
        val localPath = "${resolveIncomingDirectory()}/$fileName"
        fileTransfers.blockingTransfer(fileName, TransferDirection.DOWNLOAD) {
            when {
                remotePath.startsWith(WINDOWS_ROOT) -> {
                    val owner = ensureSftpOpen()
                    val windowsPath = remotePath.removePrefix(WINDOWS_ROOT).removePrefix("/")
                    withContext(Dispatchers.IO) { PlatformRust.rdpSftpDownloadOwned(owner, windowsPath, localPath) }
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
        }.getOrThrow()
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
        return runSuspendCatching {
            val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
            fileTransfers.blockingTransfer(fileName, TransferDirection.UPLOAD) {
                when (target.backend) {
                    RdpUploadBackend.WINDOWS_SFTP -> {
                        val owner = ensureSftpOpen()
                        val remotePath =
                            if (target.directory.isBlank()) {
                                fileName
                            } else {
                                "${target.directory.trimEnd('/')}/$fileName"
                            }
                        withContext(Dispatchers.IO) { PlatformRust.rdpSftpUploadOwned(owner, localPath, remotePath) }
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
            }.getOrThrow()
        }
    }

    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Audio is not available over RDP")

    private fun refreshDisplays(updateMetrics: Boolean = true) {
        val displays = PlatformRust.rdpListDisplays()
        if (displays.isNotEmpty()) {
            _displays.value = displays.map { it.toRemoteDisplay() }
            val primary = displays.firstOrNull { it.primary } ?: displays.first()
            if (updateMetrics) _metrics.value = _metrics.value.copy(resolution = Resolution(primary.width, primary.height))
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
        if (updateMetrics) _metrics.value = _metrics.value.copy(resolution = Resolution(width, height))
    }

    private suspend fun ensureSftpOpen(): ULong {
        val generation = nativeToken
            ?: throw UnavailableProtocolOperation("The RDP session was replaced")
        val tunnel = nativeOwner.withLock {
            if (nativeToken != generation) throw UnavailableProtocolOperation("The RDP session was replaced")
            sshTunnel ?: throw UnsupportedProtocolOperation("Windows RDP directories require an OpenSSH tunnel")
        }
        withContext(Dispatchers.IO) {
            if (!PlatformRust.rdpSftpIsOpenOwned(generation)) {
                PlatformRust.rdpSftpOpenOwned(generation, tunnel.toRust())
            }
            check(PlatformRust.rdpSftpIsOpenOwned(generation)) {
                throw FailedProtocolOperation("Windows RDP SFTP session could not be opened")
            }
        }
        return generation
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

    private fun pollNativeFrame(): VideoFrame? {
        val frame = PlatformRust.rdpPoll()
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
        return frame
    }

    private suspend fun pumpFrames() {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        var nextDisplayRefresh = windowStart + 1_000
        try {
            while (scope.isActive && isConnected) {
                val backend = nativeSessionBackend
                val frame = if (backend == null) {
                    nativeOwner.withLock {
                        if (nativeToken == null || runCatching { PlatformRust.rdpSessionToken() }.getOrNull() != nativeToken) {
                            isConnected = false
                            _videoFrames.value = null
                            connectionEventsChannel.trySend(
                                ConnectionEvent.UnrecoverableError(UnavailableProtocolOperation("The RDP session was replaced")),
                            )
                            throw CancellationException("RDP session replaced")
                        }
                        pollNativeFrame()
                    }
                } else backend.poll()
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
                val now = Clock.System.now().toEpochMilliseconds()
                if (backend == null && now >= nextDisplayRefresh) {
                    refreshDisplays(updateMetrics = false)
                    nextDisplayRefresh = now + 1_000
                }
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
        private val nativeOwner = Mutex()
        private const val MAX_RECONNECT_ATTEMPTS = 5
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
