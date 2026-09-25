package com.lumina.engine.vnc

import com.lumina.engine.platform.PlatformRust
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.TransferDirection
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Composite VNC session: RFB for video/input; optional Lumina QUIC on port 4433 for files.
 * See `plans/transport-architecture.md` (VNC composite sessions).
 */
class VncFileChannel {
    private val _progress = MutableSharedFlow<FileTransferProgress>(extraBufferCapacity = 4)
    val progress: SharedFlow<FileTransferProgress> = _progress.asSharedFlow()

    /**
     * Serializes open/close so concurrent callers cannot interleave native setup with native
     * teardown (the old open() raced its own check-then-act window against close()).
     */
    private val stateMutex = Mutex()

    private enum class Lifecycle { CLOSED, OPENING, OPEN }

    private var lifecycle = Lifecycle.CLOSED
    private var openHost: String? = null

    fun isOpen(): Boolean = PlatformRust.vncFileChannelIsOpen()

    suspend fun open(vncHostAddress: String?, credential: String?) = stateMutex.withLock {
        val quicAddr =
            resolveLuminaQuicAddress(vncHostAddress)
                ?: error("Cannot resolve Lumina QUIC address from VNC host")
        if (lifecycle == Lifecycle.OPEN && openHost == quicAddr && isOpen()) return@withLock

        closeLocked()
        lifecycle = Lifecycle.OPENING
        try {
            val certPath = resolveHostCertPath("host-cert.der")
            PlatformRust.vncFileChannelSetIncomingDirectory(resolveIncomingDirectory())
            PlatformRust.vncFileChannelStartProgressPump { transferId, transferred, total ->
                _progress.tryEmit(
                    FileTransferProgress(
                        transferId = transferId,
                        bytesTransferred = transferred,
                        totalBytes = total,
                    ),
                )
            }
            PlatformRust.vncFileChannelOpen(quicAddr, certPath, credential)
            openHost = quicAddr
            lifecycle = Lifecycle.OPEN
        } catch (error: Throwable) {
            lifecycle = Lifecycle.CLOSED
            throw error
        }
    }

    suspend fun close() = stateMutex.withLock {
        closeLocked()
    }

    /** Caller must hold [stateMutex]. */
    private fun closeLocked() {
        // Stop the native progress pump first so no callback fires into this
        // channel while the QUIC connection below tears down; idempotent and
        // no-op-safe by Rust design. The session id is for native logging only
        // (the file channel is process-global).
        PlatformRust.vncStopFileProgressPump("vnc-file-channel")
        if (isOpen()) {
            PlatformRust.vncFileChannelClose()
        }
        openHost = null
        lifecycle = Lifecycle.CLOSED
    }

    fun startTransfer(path: String, direction: TransferDirection): String = PlatformRust.vncFileChannelStartTransfer(path, direction.name)

    fun requestDownload(remotePath: String): String = PlatformRust.vncFileChannelRequestDownload(remotePath)
}
