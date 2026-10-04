package com.lumina.engine.rust

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.platform.RustDiscoveredHost
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.VideoFrame
import uniffi.lumina_ffi.AudioCallback
import uniffi.lumina_ffi.ChatCallback
import uniffi.lumina_ffi.ClipboardCallback
import uniffi.lumina_ffi.CollabCallback
import uniffi.lumina_ffi.FileTransferCallback
import uniffi.lumina_ffi.FrameCallback
import uniffi.lumina_ffi.LuminaDiscoveredHost
import uniffi.lumina_ffi.LuminaDisplay
import uniffi.lumina_ffi.LuminaEncodedPacket
import uniffi.lumina_ffi.LuminaVideoFrame
import uniffi.lumina_ffi.LuminaVncClipboardCallback
import uniffi.lumina_ffi.LuminaVncConnectConfig
import uniffi.lumina_ffi.LuminaVncSshConfig
import uniffi.lumina_ffi.MetricsCallback
import uniffi.lumina_ffi.NativeViewerSession

internal object UniffiBridgeCore {
    init {
        NativeCallbackThreads.ensureConfigured()
    }

    fun runtimeIdentity(): String = uniffi.lumina_ffi.runtimeIdentity()

    fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String) {
        uniffi.lumina_ffi.initialize(sessionId, relayEndpoint, capabilitiesJson)
    }

    fun connect() = ffiJvmCall { uniffi.lumina_ffi.connect() }

    fun connectedEndpoint(): String? = uniffi.lumina_ffi.connectedEndpoint()

    fun negotiatedVideoCodec(): String? = uniffi.lumina_ffi.negotiatedVideoCodec()

    fun disconnect() = ffiJvmCall { uniffi.lumina_ffi.disconnect() }

    fun companionRequest(actionJson: String): String = uniffi.lumina_ffi.companionRequest(actionJson)

    fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        uniffi.lumina_ffi.startMetricsPump(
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
        uniffi.lumina_ffi.startCursorPump(object : uniffi.lumina_ffi.CursorCallback {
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
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    ) {
        uniffi.lumina_ffi.startControlPump(
            object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardTextCallback(text)
                }

                override fun onClipboardImage(mimeType: String, data: ByteArray) {
                    clipboardImageCallback(mimeType, data)
                }
            },
            object : FileTransferCallback {
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    fileProgressCallback(
                        transferId,
                        bytesTransferred.toLong(),
                        totalBytes.toLong(),
                    )
                }
            },
            object : CollabCallback {
                override fun onCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            object : AudioCallback {
                override fun onAudioFrame(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: ByteArray) {
                    audioCallback(
                        timestampUs.toLong(),
                        sampleRate.toInt(),
                        channels.toInt(),
                        samples,
                    )
                }
            },
            object : ChatCallback {
                override fun onChat(text: String, fromHost: Boolean, timestampUs: ULong) {
                    chatCallback(text, fromHost, timestampUs.toLong())
                }
            },
        )
    }

    fun sendInput(serialized: String) = ffiJvmCall { uniffi.lumina_ffi.sendInput(serialized) }

    fun sendTextInput(text: String) = ffiJvmCall { uniffi.lumina_ffi.sendTextInput(text) }

    fun sendPowerAction(action: String) = ffiJvmCall { uniffi.lumina_ffi.sendPowerAction(action) }

    fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) = ffiJvmCall {
        uniffi.lumina_ffi.sendStreamConfig(
            maxWidth.toUInt(),
            maxHeight.toUInt(),
            bitrateKbps.toUInt(),
            maxFps.toUInt(),
            colorSpace,
        )
    }

    fun sendClipboard(text: String) = ffiJvmCall { uniffi.lumina_ffi.sendClipboard(text) }

    fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) = ffiJvmCall {
        uniffi.lumina_ffi.sendClipboardPayload(
            text = text,
            mimeType = mimeType,
            imageData = imageData,
        )
    }

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) = ffiJvmCall {
        uniffi.lumina_ffi.sendCollabCursor(participantId, name, x, y, active)
    }

    fun sendWhiteboard(pathsJson: String) = ffiJvmCall {
        uniffi.lumina_ffi.sendWhiteboard(pathsJson)
    }

    fun sendChat(text: String) = ffiJvmCall {
        uniffi.lumina_ffi.sendChat(text)
    }

    fun captureScreenshot(): RustVideoFrame = ffiJvmCall {
        val frame = uniffi.lumina_ffi.captureScreenshot()
        RustVideoFrame(
            width = frame.width.toInt(),
            height = frame.height.toInt(),
            timestampUs = frame.timestampUs.toLong(),
            data = frame.data,
            stride = frame.stride.toInt(),
        )
    }

    fun requestSwitchSides() = ffiJvmCall {
        uniffi.lumina_ffi.requestSwitchSides()
    }

    fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) = ffiJvmCall {
        uniffi.lumina_ffi.sendSessionTransfer(transferId, fromDevice, toDevice, message)
    }

    fun startVpnTunnel(configJson: String) = ffiJvmCall {
        uniffi.lumina_ffi.startVpnTunnel(configJson)
    }

    fun stopVpnTunnel() = ffiJvmCall {
        uniffi.lumina_ffi.stopVpnTunnel()
    }

    fun setReverseScroll(enabled: Boolean) = ffiJvmCall {
        uniffi.lumina_ffi.setReverseScroll(enabled)
    }

    fun tcpTunnelOpen(localPort: Int): String = ffiJvmCall {
        uniffi.lumina_ffi.tcpTunnelOpen(localPort.toUShort())
    }

    fun tcpTunnelClose(tunnelId: String) = ffiJvmCall {
        uniffi.lumina_ffi.tcpTunnelClose(tunnelId)
    }

    fun tcpTunnelList(): List<String> = ffiJvmCall {
        uniffi.lumina_ffi.tcpTunnelList()
    }

    fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = ffiJvmCall {
        uniffi.lumina_ffi.secretSeal(key, plaintext)
    }

    fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = ffiJvmCall {
        uniffi.lumina_ffi.secretOpen(key, ciphertext)
    }

    fun setIncomingDirectory(path: String) {
        uniffi.lumina_ffi.setIncomingDirectory(path)
    }

    fun startFileTransfer(path: String, direction: String): String = ffiJvmCall { uniffi.lumina_ffi.startFileTransfer(path, direction) }

    fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        ffiJvmCall { uniffi.lumina_ffi.startFileTransferTo(path, direction, remotePath) }

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing =
        ffiJvmCall { toRemoteDirectoryListing(uniffi.lumina_ffi.fetchRemoteDirectory(path)) }

    fun requestRemoteFileDownload(path: String): String = ffiJvmCall { uniffi.lumina_ffi.requestRemoteFileDownload(path) }

    fun getDisplays(): List<RemoteDisplay> = uniffi.lumina_ffi.getDisplays().map(::toRemoteDisplay)

    fun fetchDisplays(): List<RemoteDisplay> = ffiJvmCall { uniffi.lumina_ffi.fetchDisplays().map(::toRemoteDisplay) }

    fun selectDisplay(index: Int) = ffiJvmCall { uniffi.lumina_ffi.selectDisplay(index.toUInt()) }

    fun startAudio() {
        uniffi.lumina_ffi.startAudio()
    }

    fun stopAudio() {
        uniffi.lumina_ffi.stopAudio()
    }

    fun sendAudio(samples: ByteArray) = ffiJvmCall { uniffi.lumina_ffi.sendAudio(samples) }

    fun startHost(bindAddr: String, certPath: String, fps: Int) =
        ffiJvmCall { uniffi.lumina_ffi.startHost(bindAddr, certPath, fps.toUInt()) }

    /** Host side: expected E2EE credential (device password / access code); null => ECDHE-only. */
    fun setHostCredential(credential: String?) = ffiJvmCall { uniffi.lumina_ffi.setHostCredential(credential) }

    /** Viewer side: shared E2EE credential proven during the handshake; null => ECDHE-only. */
    fun setSessionCredential(credential: String?) = ffiJvmCall { uniffi.lumina_ffi.setSessionCredential(credential) }

    fun setHostInputCallback(callback: uniffi.lumina_ffi.HostInputCallback) =
        ffiJvmCall { uniffi.lumina_ffi.setHostInputCallback(callback) }

    fun stopHost() = ffiJvmCall { uniffi.lumina_ffi.stopHost() }

    fun hostIsViewerConnected(): Boolean = uniffi.lumina_ffi.hostIsViewerConnected()

    fun hostStreamConfig(): HostStreamRuntimeConfig {
        val config = uniffi.lumina_ffi.hostStreamConfig()
        return HostStreamRuntimeConfig(
            maxWidth = config.maxWidth.toInt(),
            maxHeight = config.maxHeight.toInt(),
            bitrateKbps = config.bitrateKbps.toInt(),
            maxFps = config.maxFps.toInt(),
        )
    }

    fun hostSendVideoPacket(packet: LuminaEncodedPacket) = ffiJvmCall { uniffi.lumina_ffi.hostSendVideoPacket(packet) }

    fun hostSendAudio(samples: ByteArray) = ffiJvmCall { uniffi.lumina_ffi.hostSendAudio(samples) }

    fun toRemoteDisplay(display: LuminaDisplay): RemoteDisplay = RemoteDisplay(
        index = display.index.toInt(),
        width = display.width.toInt(),
        height = display.height.toInt(),
        name = display.name,
        primary = display.primary,
    )

    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = ffiJvmCall {
        uniffi.lumina_ffi.mdnsDiscoverHosts(timeoutMs.toULong()).map(::toRustDiscoveredHost)
    }

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = ffiJvmCall {
        uniffi.lumina_ffi.vncDiscoverHosts(timeoutMs.toULong()).map(::toRustDiscoveredHost)
    }

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) =
        ffiJvmCall { uniffi.lumina_ffi.mdnsAdvertise(hostId, name, port.toUShort(), platform) }

    fun mdnsStopAdvertising() = ffiJvmCall { uniffi.lumina_ffi.mdnsStopAdvertising() }

    fun rdpConnectConfig(config: uniffi.lumina_ffi.LuminaRdpConnectConfig) = ffiJvmCall { uniffi.lumina_ffi.rdpConnectConfig(config) }

    fun rdpDisconnect() {
        uniffi.lumina_ffi.rdpDisconnect()
    }

    fun rdpWidth(): Int = ffiJvmCall { uniffi.lumina_ffi.rdpWidth().toInt() }

    fun rdpHeight(): Int = ffiJvmCall { uniffi.lumina_ffi.rdpHeight().toInt() }

    fun rdpDesktopName(): String = ffiJvmCall { uniffi.lumina_ffi.rdpDesktopName() }

    fun rdpRequestFrame() = ffiJvmCall { uniffi.lumina_ffi.rdpRequestFrame() }

    fun rdpPoll(): VideoFrame? = ffiJvmCall { uniffi.lumina_ffi.rdpPoll()?.let(::toVideoFrame) }

    fun rdpSendPointer(x: Int, y: Int, buttonMask: Int) = ffiJvmCall {
        uniffi.lumina_ffi.rdpSendPointer(x.toUShort(), y.toUShort(), buttonMask.toUByte())
    }

    fun rdpSendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) = ffiJvmCall {
        uniffi.lumina_ffi.rdpSendWheel(x.toUShort(), y.toUShort(), deltaX, deltaY)
    }

    fun rdpSendKey(keyCode: Int, pressed: Boolean) = ffiJvmCall { uniffi.lumina_ffi.rdpSendKey(keyCode.toUInt(), pressed) }

    fun rdpListDisplays(): List<com.lumina.engine.platform.RustRdpDisplay> = ffiJvmCall {
        uniffi.lumina_ffi.rdpListDisplays().map { display ->
            com.lumina.engine.platform.RustRdpDisplay(
                index = display.index.toInt(),
                width = display.width.toInt(),
                height = display.height.toInt(),
                name = display.name,
                primary = display.primary,
            )
        }
    }

    fun rdpSelectDisplay(index: Int) = ffiJvmCall { uniffi.lumina_ffi.rdpSelectDisplay(index.toUInt()) }

    fun rdpSendClipboardText(text: String) = ffiJvmCall { uniffi.lumina_ffi.rdpSendClipboardText(text) }

    fun rdpSendClipboardImage(data: ByteArray, mimeType: String?) = ffiJvmCall { uniffi.lumina_ffi.rdpSendClipboardImage(data, mimeType) }

    fun rdpRequestRemoteClipboard() = ffiJvmCall { uniffi.lumina_ffi.rdpRequestRemoteClipboard() }

    fun rdpPollClipboardText(): String? = ffiJvmCall { uniffi.lumina_ffi.rdpPollClipboardText() }

    fun rdpPollClipboardImage(): ByteArray? = ffiJvmCall { uniffi.lumina_ffi.rdpPollClipboardImage() }

    fun rdpPollAudioPcm(): List<ByteArray> = ffiJvmCall { uniffi.lumina_ffi.rdpPollAudioPcm() }

    fun rdpShareListDirectory(path: String): com.lumina.engine.platform.RustSftpListing = ffiJvmCall {
        val listing = uniffi.lumina_ffi.rdpShareListDirectory(path)
        com.lumina.engine.platform.RustSftpListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.map { entry ->
                com.lumina.engine.platform.RustSftpEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDir,
                    sizeBytes = entry.sizeBytes.toLong(),
                )
            },
        )
    }

    fun rdpShareReadBytes(remotePath: String, maxBytes: Long): ByteArray =
        ffiJvmCall { uniffi.lumina_ffi.rdpShareReadBytes(remotePath, maxBytes.toULong()) }

    fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpShareWriteBytes(data, remotePath).toLong() }

    fun rdpShareUploadLocal(localPath: String, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpShareUploadLocal(localPath, remotePath).toLong() }

    fun rdpShareDownload(remotePath: String, localPath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpShareDownload(remotePath, localPath).toLong() }

    fun rdpSftpOpen(config: com.lumina.engine.platform.VncSshConfig) = ffiJvmCall {
        uniffi.lumina_ffi.rdpSftpOpen(
            LuminaVncSshConfig(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUShort().takeIf { config.remotePort > 0 },
            ),
        )
    }

    fun rdpSftpClose() {
        uniffi.lumina_ffi.rdpSftpClose()
    }

    fun rdpSftpIsOpen(): Boolean = uniffi.lumina_ffi.rdpSftpIsOpen()

    fun rdpSftpList(path: String): com.lumina.engine.platform.RustSftpListing = ffiJvmCall {
        val listing = uniffi.lumina_ffi.rdpSftpList(path)
        com.lumina.engine.platform.RustSftpListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.map { entry ->
                com.lumina.engine.platform.RustSftpEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDir,
                    sizeBytes = entry.sizeBytes.toLong(),
                )
            },
        )
    }

    fun rdpSftpDownload(remotePath: String, localPath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpSftpDownload(remotePath, localPath).toLong() }

    fun rdpSftpUpload(localPath: String, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpSftpUpload(localPath, remotePath).toLong() }

    fun vncConnect(endpoint: String, password: String?) = ffiJvmCall { uniffi.lumina_ffi.vncConnect(endpoint, password) }

    fun vncConnectConfig(config: LuminaVncConnectConfig) = ffiJvmCall { uniffi.lumina_ffi.vncConnectConfig(config) }

    fun vncDisconnect() {
        uniffi.lumina_ffi.vncDisconnect()
    }

    fun vncWidth(): Int = ffiJvmCall { uniffi.lumina_ffi.vncWidth().toInt() }

    fun vncHeight(): Int = ffiJvmCall { uniffi.lumina_ffi.vncHeight().toInt() }

    fun vncDesktopName(): String = ffiJvmCall { uniffi.lumina_ffi.vncDesktopName() }

    fun vncListDisplays(): List<com.lumina.engine.platform.RustVncDisplay> = ffiJvmCall {
        uniffi.lumina_ffi.vncListDisplays().map { display ->
            com.lumina.engine.platform.RustVncDisplay(
                index = display.index.toInt(),
                width = display.width.toInt(),
                height = display.height.toInt(),
                name = display.name,
                primary = display.primary,
            )
        }
    }

    fun vncSelectDisplay(index: Int) = ffiJvmCall { uniffi.lumina_ffi.vncSelectDisplay(index.toUInt()) }

    fun vncRequestFrame() = ffiJvmCall { uniffi.lumina_ffi.vncRequestFrame() }

    fun vncPoll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit = {}): VideoFrame? = ffiJvmCall {
        uniffi.lumina_ffi
            .vncPoll(
                object : LuminaVncClipboardCallback {
                    override fun onClipboard(text: String) {
                        onClipboard(text)
                    }

                    override fun onClipboardImage(mimeType: String, data: ByteArray) {
                        if (data.isNotEmpty()) {
                            onClipboardImage(data)
                        }
                    }
                },
            )?.let(::toVideoFrame)
    }

    fun vncCursorRgba(): com.lumina.engine.platform.RustVncCursor? = ffiJvmCall {
        uniffi.lumina_ffi.vncCursorRgba()?.let { cursor ->
            com.lumina.engine.platform.RustVncCursor(
                width = cursor.width.toInt(),
                height = cursor.height.toInt(),
                hotspotX = cursor.hotspotX.toInt(),
                hotspotY = cursor.hotspotY.toInt(),
                rgba = cursor.rgba,
            )
        }
    }

    fun vncSendPointer(x: Int, y: Int, buttonMask: Int) = ffiJvmCall {
        uniffi.lumina_ffi.vncSendPointer(x.toUShort(), y.toUShort(), buttonMask.toUByte())
    }

    fun vncSendKey(keySym: Int, pressed: Boolean) = ffiJvmCall { uniffi.lumina_ffi.vncSendKey(keySym.toUInt(), pressed) }

    fun vncSendClipboard(text: String) = ffiJvmCall { uniffi.lumina_ffi.vncSendClipboard(text) }

    fun vncSendClipboardImage(data: ByteArray, mimeType: String?) = ffiJvmCall { uniffi.lumina_ffi.vncSendClipboardImage(data, mimeType) }

    fun vncFileChannelOpen(hostAddr: String, certPath: String, credential: String?) =
        ffiJvmCall { uniffi.lumina_ffi.vncFileChannelOpen(hostAddr, certPath, credential) }

    fun vncFileChannelClose() {
        uniffi.lumina_ffi.vncFileChannelClose()
    }

    fun vncFileChannelIsOpen(): Boolean = uniffi.lumina_ffi.vncFileChannelIsOpen()

    fun vncFileChannelSetIncomingDirectory(path: String) {
        uniffi.lumina_ffi.vncFileChannelSetIncomingDirectory(path)
    }

    fun vncFileChannelStartProgressPump(onProgress: (String, Long, Long) -> Unit) {
        uniffi.lumina_ffi.vncFileChannelStartProgressPump(
            object : FileTransferCallback {
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    onProgress(transferId, bytesTransferred.toLong(), totalBytes.toLong())
                }
            },
        )
    }

    fun vncStopFileProgressPump(sessionId: String) {
        uniffi.lumina_ffi.vncStopFileProgressPump(sessionId)
    }

    fun vncFileChannelStartTransfer(path: String, direction: String): String =
        ffiJvmCall { uniffi.lumina_ffi.vncFileChannelStartTransfer(path, direction) }

    fun vncFileChannelRequestDownload(remotePath: String): String =
        ffiJvmCall { uniffi.lumina_ffi.vncFileChannelRequestDownload(remotePath) }

    fun vncSftpOpen(config: com.lumina.engine.platform.VncSshConfig) = ffiJvmCall {
        uniffi.lumina_ffi.vncSftpOpen(
            LuminaVncSshConfig(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUShort().takeIf { config.remotePort > 0 },
            ),
        )
    }

    fun vncSftpClose() {
        uniffi.lumina_ffi.vncSftpClose()
    }

    fun vncSftpIsOpen(): Boolean = uniffi.lumina_ffi.vncSftpIsOpen()

    fun vncSftpList(path: String): com.lumina.engine.platform.RustSftpListing = ffiJvmCall {
        val listing = uniffi.lumina_ffi.vncSftpList(path)
        com.lumina.engine.platform.RustSftpListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.map { entry ->
                com.lumina.engine.platform.RustSftpEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDir,
                    sizeBytes = entry.sizeBytes.toLong(),
                )
            },
        )
    }

    fun vncSftpDownload(remotePath: String, localPath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.vncSftpDownload(remotePath, localPath).toLong() }

    fun vncSftpUpload(localPath: String, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.vncSftpUpload(localPath, remotePath).toLong() }

    fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.vncSftpUploadBytes(data, remotePath).toLong() }

    fun vncSftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? =
        ffiJvmCall { uniffi.lumina_ffi.vncSftpReadBytes(remotePath, maxBytes.toULong()) }

    fun vncSshExec(command: String): com.lumina.engine.platform.RustSshExecResult = ffiJvmCall {
        val result = uniffi.lumina_ffi.vncSshExec(command)
        com.lumina.engine.platform.RustSshExecResult(
            exitCode = result.exitCode,
            output = result.output,
        )
    }

    fun certFingerprint(certPath: String): String = ffiJvmCall { uniffi.lumina_ffi.certFingerprintFromPath(certPath) }

    fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) = ffiJvmCall {
        uniffi.lumina_ffi.webrtcConnectViewer(
            signalingUrl,
            sessionId,
            sessionToken,
            certPath,
            stunUrl,
        )
    }

    fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) = ffiJvmCall {
        uniffi.lumina_ffi.webrtcConnectHost(signalingUrl, sessionId, sessionToken, stunUrl)
    }

    fun webrtcDisconnect() {
        uniffi.lumina_ffi.webrtcDisconnect()
    }

    fun webrtcStopEncodedFramePump(sessionId: String) {
        uniffi.lumina_ffi.webrtcStopEncodedFramePump(sessionId)
    }

    fun webrtcStopControlPump(sessionId: String) {
        uniffi.lumina_ffi.webrtcStopControlPump(sessionId)
    }

    fun webrtcIsConnected(): Boolean = uniffi.lumina_ffi.webrtcIsConnected()

    fun webrtcSendInput(serialized: String) = ffiJvmCall { uniffi.lumina_ffi.webrtcSendInput(serialized) }

    fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        uniffi.lumina_ffi.webrtcStartFramePump(
            object : uniffi.lumina_ffi.FrameCallback {
                override fun onFrame(frame: LuminaVideoFrame) {
                    frameCallback(
                        RustVideoFrame(
                            width = frame.width.toInt(),
                            height = frame.height.toInt(),
                            timestampUs = frame.timestampUs.toLong(),
                            data = frame.data,
                            stride = frame.stride.toInt(),
                        ),
                    )
                }
            },
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    metricsCallback(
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

    fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    ) {
        uniffi.lumina_ffi.webrtcStartControlPump(
            object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardTextCallback(text)
                }

                override fun onClipboardImage(mimeType: String, data: ByteArray) {
                    clipboardImageCallback(mimeType, data)
                }
            },
            object : FileTransferCallback {
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    fileProgressCallback(
                        transferId,
                        bytesTransferred.toLong(),
                        totalBytes.toLong(),
                    )
                }
            },
            object : CollabCallback {
                override fun onCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            object : AudioCallback {
                override fun onAudioFrame(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: ByteArray) {
                    audioCallback(
                        timestampUs.toLong(),
                        sampleRate.toInt(),
                        channels.toInt(),
                        samples,
                    )
                }
            },
            object : ChatCallback {
                override fun onChat(text: String, fromHost: Boolean, timestampUs: ULong) {
                    chatCallback(text, fromHost, timestampUs.toLong())
                }
            },
        )
    }

    private fun toRustDiscoveredHost(host: LuminaDiscoveredHost): RustDiscoveredHost = RustDiscoveredHost(
        id = host.id,
        name = host.name,
        address = host.address,
        port = host.port.toInt(),
        platform = host.platform,
    )

    private fun toVideoFrame(frame: LuminaVideoFrame): VideoFrame = VideoFrame(
        width = frame.width.toInt(),
        height = frame.height.toInt(),
        timestampUs = frame.timestampUs.toLong(),
        data = frame.data,
        stride = frame.stride.toInt(),
    )

    internal fun toRemoteDirectoryListing(listing: uniffi.lumina_ffi.LuminaRemoteDirListing): RemoteDirectoryListing =
        RemoteDirectoryListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries =
            listing.entries.map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDir,
                    sizeBytes = entry.sizeBytes.toLong(),
                )
            },
            shortcuts =
            listing.shortcuts.map { shortcut ->
                RemoteDirShortcut(
                    id = shortcut.id,
                    label = shortcut.label,
                    path = shortcut.path,
                )
            },
            error = listing.error,
        )
}

/**
 * Small JVM-side adapter for the generated explicit viewer handle. Keeping
 * callback conversion here lets platform bridges own only session lifecycle
 * and routing, while legacy free-function helpers remain unchanged.
 */
internal class NativeViewerSessionAdapter private constructor(private val native: NativeViewerSession) {
    val generation: Long get() = native.generation().toLong()
    companion object {
        fun open(sessionId: String, relayEndpoint: String?, capabilitiesJson: String): NativeViewerSessionAdapter =
            NativeViewerSessionAdapter(NativeViewerSession.open(sessionId, relayEndpoint, capabilitiesJson))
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
