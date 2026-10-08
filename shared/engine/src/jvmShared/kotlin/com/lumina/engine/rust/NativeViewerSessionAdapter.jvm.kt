package com.lumina.engine.rust

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.FileTransferFailure
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.TransferDirection
import uniffi.lumina_ffi.AudioCallback
import uniffi.lumina_ffi.ChatCallback
import uniffi.lumina_ffi.ClipboardCallback
import uniffi.lumina_ffi.CollabCallback
import uniffi.lumina_ffi.FileTransferCallback
import uniffi.lumina_ffi.FrameCallback
import uniffi.lumina_ffi.LuminaEncodedPacket
import uniffi.lumina_ffi.LuminaVideoFrame
import uniffi.lumina_ffi.MetricsCallback
import uniffi.lumina_ffi.NativeViewerSession

/**
 * Callback conversion and commands for one explicit native viewer handle.
 * Platform bridges own lifecycle; calls never resolve an active-session facade.
 */
internal class NativeViewerSessionAdapter private constructor(private val native: NativeViewerSession) {
    val generation: Long = native.generation().toLong()
    companion object {
        fun open(sessionId: String, relayEndpoint: String?, capabilitiesJson: String): NativeViewerSessionAdapter =
            NativeViewerSessionAdapter(NativeViewerSession.open(sessionId, relayEndpoint, capabilitiesJson))
    }

    fun negotiatedVideoCodec(): String? = native.negotiatedVideoCodec()

    fun fetchDisplays(): List<RemoteDisplay> = native.fetchDisplays().map(UniffiBridgeCore::toRemoteDisplay)

    fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) = ffiJvmCall {
        native.webrtcConnectViewer(signalingUrl, sessionId, sessionToken, certPath, stunUrl)
    }

    fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) = ffiJvmCall {
        native.webrtcConnectHost(signalingUrl, sessionId, sessionToken, stunUrl)
    }

    fun webrtcDisconnect() = native.webrtcDisconnect()

    fun webrtcIsConnected(): Boolean = native.webrtcIsConnected()

    fun stopWebrtcPumps() = native.webrtcStopPumps()

    fun sendWhiteboard(pathsJson: String) = native.sendWhiteboard(pathsJson)

    fun sendChat(text: String) = native.sendChat(text)

    fun requestSwitchSides() = native.requestSwitchSides()

    fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) =
        native.sendSessionTransfer(transferId, fromDevice, toDevice, message)

    fun startVpnTunnel(configJson: String) = native.startVpnTunnel(configJson)

    fun stopVpnTunnel() = native.stopVpnTunnel()

    fun tcpTunnelOpen(localPort: Int): String = native.tcpTunnelOpen(localPort.toUShort())

    fun tcpTunnelClose(tunnelId: String) = native.tcpTunnelClose(tunnelId)

    fun tcpTunnelList(): List<String> = native.tcpTunnelList()

    fun startEncodedFramePump(callback: (LuminaEncodedPacket) -> Unit) {
        native.startEncodedFramePump(object : uniffi.lumina_ffi.EncodedPacketCallback {
            override fun onPacket(packet: LuminaEncodedPacket) = callback(packet)
        })
    }

    fun startWebrtcEncodedFramePump(callback: (LuminaEncodedPacket) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        native.webrtcStartEncodedFramePump(
            object : uniffi.lumina_ffi.EncodedPacketCallback {
                override fun onPacket(packet: LuminaEncodedPacket) = callback(packet)
            },
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    metricsCallback(metrics.toRustMetrics())
                }
            },
        )
    }

    fun startWebrtcFramePump(callback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        val ownerGeneration = generation
        native.webrtcStartFramePump(
            object : FrameCallback {
                override fun onFrame(frame: LuminaVideoFrame) {
                    callback(
                        RustVideoFrame(
                            width = frame.width.toInt(),
                            height = frame.height.toInt(),
                            timestampUs = frame.timestampUs.toLong(),
                            data = frame.data,
                            stride = frame.stride.toInt(),
                            nativeSessionGeneration = ownerGeneration,
                        ),
                    )
                }
            },
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    metricsCallback(metrics.toRustMetrics())
                }
            },
        )
    }

    fun captureScreenshot(): RustVideoFrame = ffiJvmCall {
        val frame = native.captureScreenshot()
        RustVideoFrame(
            width = frame.width.toInt(),
            height = frame.height.toInt(),
            timestampUs = frame.timestampUs.toLong(),
            data = frame.data,
            stride = frame.stride.toInt(),
        )
    }

    fun connect() = ffiJvmCall { native.connect() }

    fun requestVideoRecovery() = ffiJvmCall { native.requestVideoRecovery() }

    fun connectedEndpoint(): String? = native.connectedEndpoint()

    fun disconnect() = native.disconnect()

    fun close() = native.close()

    fun setCredential(credential: String?) = native.setCredential(credential)

    fun sendInput(serialized: String) = native.sendInput(serialized)

    fun sendTextInput(text: String) = native.sendTextInput(text)

    fun sendPowerAction(action: String) = native.sendPowerAction(action)

    fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) = ffiJvmCall {
        native.sendStreamConfig(
            maxWidth.toUInt(),
            maxHeight.toUInt(),
            bitrateKbps.toUInt(),
            maxFps.toUInt(),
            colorSpace,
        )
    }

    fun sendClipboard(text: String) = native.sendClipboard(text)

    fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) =
        native.sendClipboardPayload(text, mimeType, imageData)

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) =
        native.sendCollabCursor(participantId, name, x, y, active)

    fun setReverseScroll(enabled: Boolean) = native.setReverseScroll(enabled)

    fun startAudio() = native.startAudio()

    fun stopAudio() = native.stopAudio()

    fun sendAudio(samples: ByteArray) = native.sendAudio(samples)

    fun startFileTransfer(path: String, direction: String, remotePath: String?): String =
        native.startFileTransfer(path, direction, remotePath)

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing =
        UniffiBridgeCore.toRemoteDirectoryListing(native.fetchRemoteDirectory(path))

    fun requestRemoteFileDownload(path: String): String = native.requestRemoteFileDownload(path)

    fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String = native.requestRemoteFolderDownload(path, cacheDirectory)

    fun uploadFolder(path: String, destination: String): String = native.uploadFolder(path, destination)

    fun fileTransfers(): List<FileTransferProgress> = native.fileTransfers().map { it.toFileProgress() }

    fun cancelFileTransfer(transferId: String) = ffiJvmCall { native.cancelFileTransfer(transferId) }

    fun desktopCompanionRequest(actionJson: String): String = native.desktopCompanionRequest(actionJson)

    fun displays(): List<RemoteDisplay> = native.displays().map(UniffiBridgeCore::toRemoteDisplay)

    fun selectDisplay(index: Int) = native.selectDisplay(index.toUInt())

    fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        val ownerGeneration = native.generation().toLong()
        native.startFramePump(
            object : FrameCallback {
                override fun onFrame(frame: LuminaVideoFrame) {
                    callback(
                        RustVideoFrame(
                            width = frame.width.toInt(),
                            height = frame.height.toInt(),
                            timestampUs = frame.timestampUs.toLong(),
                            data = frame.data,
                            stride = frame.stride.toInt(),
                            nativeSessionGeneration = ownerGeneration,
                        ),
                    )
                }
            },
        )
    }

    fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        native.startMetricsPump(
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    callback(
                        RustStreamMetrics(
                            latencyMs = metrics.latencyMs,
                            fps = metrics.fps,
                            bitrateKbps = metrics.bitrateKbps,
                            packetLoss = metrics.packetLoss,
                            jitterMs = metrics.jitterMs,
                            deliveredFrames = metrics.deliveredFrames.toLong(),
                            deliveredFps = metrics.deliveredFps,
                            decodedFrames = metrics.decodedFrames.toLong(),
                            decodedFps = metrics.decodedFps,
                            presentedFrames = metrics.presentedFrames.toLong(),
                            presentedFps = metrics.presentedFps,
                            frameAgeMs = metrics.frameAgeMs,
                            queueDepth = metrics.queueDepth.toInt(),
                            queueCapacity = metrics.queueCapacity.toInt(),
                            backpressureMs = metrics.backpressureMs,
                            backpressureEvents = metrics.backpressureEvents.toLong(),
                            desktopIdleHealthy = metrics.desktopIdleHealthy,
                        ),
                    )
                }
            },
        )
    }

    fun startCursorPump(callback: (RustRemoteCursor) -> Unit) {
        native.startCursorPump(object : uniffi.lumina_ffi.CursorCallback {
            override fun onRemoteCursor(cursor: uniffi.lumina_ffi.LuminaRemoteCursor) {
                callback(cursor.toRustCursor())
            }
        })
    }

    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        native.startControlPump(
            clipboardCallback = object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardTextCallback(text)
                }

                override fun onClipboardImage(mimeType: String, data: ByteArray) {
                    clipboardImageCallback(mimeType, data)
                }
            },
            fileCallback = object : FileTransferCallback {
                override fun onTransfersChanged(transfers: List<uniffi.lumina_ffi.LuminaFileTransfer>) {
                    fileProgressCallback(transfers.map { it.toFileProgress() })
                }
            },
            collabCallback = object : CollabCallback {
                override fun onCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            audioCallback = object : AudioCallback {
                override fun onAudioFrame(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: ByteArray) {
                    audioCallback(timestampUs.toLong(), sampleRate.toInt(), channels.toInt(), samples)
                }
            },
            chatCallback = object : ChatCallback {
                override fun onChat(text: String, fromHost: Boolean, timestampUs: ULong) {
                    chatCallback(text, fromHost, timestampUs.toLong())
                }
            },
        )
    }

    fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        native.webrtcStartControlPump(
            clipboardCallback = object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardTextCallback(text)
                }

                override fun onClipboardImage(mimeType: String, data: ByteArray) {
                    clipboardImageCallback(mimeType, data)
                }
            },
            fileCallback = object : FileTransferCallback {
                override fun onTransfersChanged(transfers: List<uniffi.lumina_ffi.LuminaFileTransfer>) {
                    fileProgressCallback(transfers.map { it.toFileProgress() })
                }
            },
            collabCallback = object : CollabCallback {
                override fun onCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            audioCallback = object : AudioCallback {
                override fun onAudioFrame(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: ByteArray) {
                    audioCallback(timestampUs.toLong(), sampleRate.toInt(), channels.toInt(), samples)
                }
            },
            chatCallback = object : ChatCallback {
                override fun onChat(text: String, fromHost: Boolean, timestampUs: ULong) {
                    chatCallback(text, fromHost, timestampUs.toLong())
                }
            },
        )
    }
}

private fun uniffi.lumina_ffi.LuminaRemoteCursor.toRustCursor() = RustRemoteCursor(
    displayIndex = displayIndex.toInt(),
    visible = visible,
    x = x,
    y = y,
    width = width.toInt(),
    height = height.toInt(),
    hotspotX = hotspotX.toInt(),
    hotspotY = hotspotY.toInt(),
    rgba = rgba,
    reset = reset,
)

private fun uniffi.lumina_ffi.LuminaStreamMetrics.toRustMetrics(): RustStreamMetrics = RustStreamMetrics(
    latencyMs = latencyMs,
    fps = fps,
    bitrateKbps = bitrateKbps,
    packetLoss = packetLoss,
    jitterMs = jitterMs,
    deliveredFrames = deliveredFrames.toLong(),
    deliveredFps = deliveredFps,
    decodedFrames = decodedFrames.toLong(),
    decodedFps = decodedFps,
    presentedFrames = presentedFrames.toLong(),
    presentedFps = presentedFps,
    frameAgeMs = frameAgeMs,
    queueDepth = queueDepth.toInt(),
    queueCapacity = queueCapacity.toInt(),
    backpressureMs = backpressureMs,
    backpressureEvents = backpressureEvents.toLong(),
    desktopIdleHealthy = desktopIdleHealthy,
)

private fun uniffi.lumina_ffi.LuminaFileTransfer.toFileProgress() = FileTransferProgress(
    transferId = transferId,
    bytesTransferred = bytesTransferred.coerceAtMost(Long.MAX_VALUE.toULong()).toLong(),
    totalBytes = totalBytes.coerceAtMost(Long.MAX_VALUE.toULong()).toLong(),
    state = when (state) {
        uniffi.lumina_ffi.LuminaFileTransferState.PENDING -> FileTransferState.Pending
        uniffi.lumina_ffi.LuminaFileTransferState.TRANSFERRING -> FileTransferState.Transferring
        uniffi.lumina_ffi.LuminaFileTransferState.WAITING_FOR_RECEIVER -> FileTransferState.WaitingForReceiver
        uniffi.lumina_ffi.LuminaFileTransferState.SAVING_RECEIVED_FILE -> FileTransferState.SavingReceivedFile
        uniffi.lumina_ffi.LuminaFileTransferState.CANCELLING -> FileTransferState.Cancelling
        uniffi.lumina_ffi.LuminaFileTransferState.COMPLETED -> FileTransferState.Completed
        uniffi.lumina_ffi.LuminaFileTransferState.CANCELLED -> FileTransferState.Cancelled
        uniffi.lumina_ffi.LuminaFileTransferState.FAILED -> FileTransferState.Failed
        uniffi.lumina_ffi.LuminaFileTransferState.INTERRUPTED -> FileTransferState.Interrupted
    },
    error = error?.let {
        when (it) {
            uniffi.lumina_ffi.LuminaFileTransferFailure.PERMISSION_DENIED -> FileTransferFailure.PermissionDenied
            uniffi.lumina_ffi.LuminaFileTransferFailure.DESTINATION_UNAVAILABLE -> FileTransferFailure.DestinationUnavailable
            uniffi.lumina_ffi.LuminaFileTransferFailure.DESTINATION_EXISTS -> FileTransferFailure.DestinationExists
            uniffi.lumina_ffi.LuminaFileTransferFailure.SOURCE_READ_FAILED -> FileTransferFailure.SourceReadFailed
            uniffi.lumina_ffi.LuminaFileTransferFailure.WRITE_FAILED -> FileTransferFailure.WriteFailed
            uniffi.lumina_ffi.LuminaFileTransferFailure.INCOMPLETE -> FileTransferFailure.Incomplete
            uniffi.lumina_ffi.LuminaFileTransferFailure.PEER_UPDATE_REQUIRED -> FileTransferFailure.PeerUpdateRequired
            uniffi.lumina_ffi.LuminaFileTransferFailure.DISCONNECTED -> FileTransferFailure.Disconnected
            uniffi.lumina_ffi.LuminaFileTransferFailure.TIMED_OUT -> FileTransferFailure.TimedOut
            uniffi.lumina_ffi.LuminaFileTransferFailure.INVALID_RESPONSE -> FileTransferFailure.InvalidResponse
        }
    },
    fileName = fileName,
    direction = when (direction) {
        uniffi.lumina_ffi.LuminaFileTransferDirection.UPLOAD -> TransferDirection.UPLOAD
        uniffi.lumina_ffi.LuminaFileTransferDirection.DOWNLOAD -> TransferDirection.DOWNLOAD
    },
    canCancel = canCancel,
    receivedFileToken = receivedFileToken,
    itemKind = when (itemKind) {
        uniffi.lumina_ffi.LuminaTransferItemKind.FILE -> com.lumina.engine.protocol.TransferItemKind.File
        uniffi.lumina_ffi.LuminaTransferItemKind.FOLDER -> com.lumina.engine.protocol.TransferItemKind.Folder
    },
    receivedFolderToken = receivedFolderToken,
    folderConfirmation = folderConfirmation?.let {
        when (it) {
            uniffi.lumina_ffi.LuminaFolderConfirmation.CONFIRMED -> com.lumina.engine.protocol.FolderConfirmation.Confirmed
            uniffi.lumina_ffi.LuminaFolderConfirmation.PUBLISHED_UNCONFIRMED ->
                com.lumina.engine.protocol.FolderConfirmation.PublishedUnconfirmed
        }
    },
)
