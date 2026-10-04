package com.lumina.engine.rust

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.protocol.RemoteDirectoryListing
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
        fileProgressCallback: (String, Long, Long) -> Unit,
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
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    fileProgressCallback(transferId, bytesTransferred.toLong(), totalBytes.toLong())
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
        fileProgressCallback: (String, Long, Long) -> Unit,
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
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    fileProgressCallback(transferId, bytesTransferred.toLong(), totalBytes.toLong())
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
