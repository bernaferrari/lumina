package com.luminaflex.engine.rdp

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.platform.PlatformRust
import com.luminaflex.engine.platform.RdpConnectOptions
import com.luminaflex.engine.platform.resolveIncomingDirectory
import com.luminaflex.engine.platform.toRemoteDisplay
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferProgress
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.TransferDirection
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** Microsoft RDP viewer — Rust [lumina-rdp] / IronRDP on desktop and Android. */
class RdpProtocolEngine : ProtocolEngine {
    override val transport: TransportType = TransportType.RDP
    override var isConnected: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionJob: Job? = null

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _clipboard = MutableSharedFlow<ClipboardPayload>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())
    private val _remoteAudio = MutableSharedFlow<AudioFrame>(extraBufferCapacity = 8)
    private var audioEnabled = false

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()
    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = emptyFlow()
    override fun observeClipboard(): Flow<ClipboardPayload> = _clipboard.asSharedFlow()
    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()
    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()
    override fun observeRemoteAudio(): Flow<AudioFrame> = _remoteAudio.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        disconnect().getOrThrow()
        val endpoint = parseRdpEndpoint(session.hostAddress)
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
        isConnected = true
        refreshDisplays()
        sessionJob = scope.launch { pumpFrames() }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        sessionJob?.cancel()
        sessionJob = null
        if (isConnected) {
            PlatformRust.rdpDisconnect()
        }
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
    }

    override suspend fun selectDisplay(index: Int): Result<Unit> = runCatching {
        check(isConnected) { "RDP not connected" }
        PlatformRust.rdpSelectDisplay(index)
        refreshDisplays()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        check(isConnected) { "RDP not connected" }
        when (event) {
            is InputEvent.MouseMove -> {
                pointerX = event.x
                pointerY = event.y
                PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseButton -> {
                val bit = when (event.button) {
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
            is InputEvent.Text -> event.text.forEach { ch ->
                PlatformRust.rdpSendKey(ch.code, true)
                PlatformRust.rdpSendKey(ch.code, false)
            }
            is InputEvent.PasteText -> event.text.forEach { ch ->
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
                val pressed = event.action != com.luminaflex.engine.protocol.TouchAction.UP &&
                    event.action != com.luminaflex.engine.protocol.TouchAction.CANCEL
                buttonMask = if (pressed) 1 else 0
                PlatformRust.rdpSendPointer(pointerX, pointerY, buttonMask)
            }
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        check(isConnected) { "RDP not connected" }
        val text = data.text?.trim().orEmpty()
        val imageBytes = data.imageBytes
        when {
            imageBytes != null && imageBytes.isNotEmpty() ->
                PlatformRust.rdpSendClipboardImage(imageBytes, data.imageMimeType)
            text.isNotEmpty() ->
                PlatformRust.rdpSendClipboardText(text)
        }
    }

    override suspend fun sendCurtain(enabled: Boolean): Result<Unit> =
        Result.failure(UnsupportedOperationException("Curtain mode is not available over RDP"))

    override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> =
        runCatching {
            val listing = PlatformRust.rdpShareListDirectory(path)
            RemoteDirectoryListing(
                currentPath = listing.currentPath,
                parentPath = listing.parentPath,
                entries = listing.entries.map { entry ->
                    RemoteFileEntry(
                        name = entry.name,
                        path = entry.path,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.sizeBytes,
                    )
                },
            )
        }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        runCatching {
            val fileName = request.path.substringAfterLast('/').substringAfterLast('\\')
            val remotePath = fileName
            val bytes = PlatformRust.rdpShareUploadLocal(request.path, remotePath)
            FileTransferHandle(id = "rdp-share-upload-$remotePath", totalBytes = bytes)
        }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> =
        runCatching {
            val fileName = remotePath.substringAfterLast('/').substringAfterLast('\\')
            val localPath = "${resolveIncomingDirectory()}/$fileName"
            val bytes = PlatformRust.rdpShareDownload(remotePath, localPath)
            FileTransferHandle(id = "rdp-share-download-$remotePath", totalBytes = bytes)
        }

    override suspend fun uploadFileToRemote(
        localPath: String,
        remoteDirectory: String,
    ): Result<FileTransferHandle> = runCatching {
        val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
        val remotePath = if (remoteDirectory.isBlank()) {
            fileName
        } else {
            "${remoteDirectory.trimEnd('/')}/$fileName"
        }
        val bytes = PlatformRust.rdpShareUploadLocal(localPath, remotePath)
        FileTransferHandle(id = "rdp-share-upload-$remotePath", totalBytes = bytes)
    }

    override suspend fun startAudio(): Result<Unit> = runCatching {
        audioEnabled = true
    }

    override suspend fun stopAudio(): Result<Unit> = runCatching {
        audioEnabled = false
    }

    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> =
        Result.failure(UnsupportedOperationException("Audio is not available over RDP"))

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
        _displays.value = listOf(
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
                        _metrics.value = _metrics.value.copy(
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
        } catch (_: Throwable) {
            isConnected = false
            _metrics.value = _metrics.value.copy(fps = 0.0)
        }
    }
}

internal data class RdpEndpoint(
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val domain: String? = null,
)

internal fun parseRdpEndpoint(raw: String?): RdpEndpoint? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim().removePrefix("rdp://")
    val credsAndHost = trimmed.split('@', limit = 2)
    val hostPart = if (credsAndHost.size == 2) credsAndHost[1] else credsAndHost[0]
    val creds = credsAndHost.getOrNull(0)?.takeIf { credsAndHost.size == 2 }
    val (host, port) = hostPart.split(':', limit = 2).let { parts ->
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