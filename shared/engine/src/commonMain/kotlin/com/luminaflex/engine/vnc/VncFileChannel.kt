package com.luminaflex.engine.vnc

import com.luminaflex.engine.platform.PlatformRust
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.resolveIncomingDirectory
import com.luminaflex.engine.protocol.FileTransferProgress
import com.luminaflex.engine.protocol.TransferDirection
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Composite VNC session: RFB for video/input; optional Lumina QUIC on port 4433 for files.
 * See `plans/transport-architecture.md` (VNC composite sessions).
 */
class VncFileChannel {
    private val _progress = MutableSharedFlow<FileTransferProgress>(extraBufferCapacity = 4)
    val progress: SharedFlow<FileTransferProgress> = _progress.asSharedFlow()

    private var openHost: String? = null

    fun isOpen(): Boolean = PlatformRust.vncFileChannelIsOpen()

    suspend fun open(vncHostAddress: String?, credential: String?) {
        val quicAddr =
            resolveLuminaQuicAddress(vncHostAddress)
                ?: error("Cannot resolve Lumina QUIC address from VNC host")
        if (openHost == quicAddr && isOpen()) return

        close()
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
    }

    fun close() {
        if (isOpen()) {
            PlatformRust.vncFileChannelClose()
        }
        openHost = null
    }

    fun startTransfer(path: String, direction: TransferDirection): String = PlatformRust.vncFileChannelStartTransfer(path, direction.name)

    fun requestDownload(remotePath: String): String = PlatformRust.vncFileChannelRequestDownload(remotePath)
}
