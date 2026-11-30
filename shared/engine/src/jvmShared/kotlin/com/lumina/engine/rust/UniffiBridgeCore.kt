package com.lumina.engine.rust

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.platform.OwnedRdpSession
import com.lumina.engine.platform.OwnedVncFrame
import com.lumina.engine.platform.OwnedVncSession
import com.lumina.engine.platform.RdpDesktop
import com.lumina.engine.platform.RustDiscoveredHost
import com.lumina.engine.platform.RustRdpDisplay
import com.lumina.engine.platform.RustSftpEntry
import com.lumina.engine.platform.RustSftpListing
import com.lumina.engine.platform.RustSshExecResult
import com.lumina.engine.platform.RustVncCursor
import com.lumina.engine.platform.RustVncDisplay
import com.lumina.engine.platform.VncDesktop
import com.lumina.engine.platform.VncSshConfig
import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.VideoFrame
import uniffi.lumina_ffi.LuminaDiscoveredHost
import uniffi.lumina_ffi.LuminaDisplay
import uniffi.lumina_ffi.LuminaEncodedPacket
import uniffi.lumina_ffi.LuminaVideoFrame
import uniffi.lumina_ffi.LuminaVncClipboardCallback
import uniffi.lumina_ffi.LuminaVncConnectConfig
import uniffi.lumina_ffi.LuminaVncSshConfig

internal object UniffiBridgeCore {
    init {
        NativeCallbackThreads.ensureConfigured()
    }

    fun runtimeIdentity(): String = uniffi.lumina_ffi.runtimeIdentity()

    fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = ffiJvmCall {
        uniffi.lumina_ffi.secretSeal(key, plaintext)
    }

    fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = ffiJvmCall {
        uniffi.lumina_ffi.secretOpen(key, ciphertext)
    }

    fun setIncomingDirectory(path: String) {
        uniffi.lumina_ffi.setIncomingDirectory(path)
    }

    fun startHost(bindAddr: String, certPath: String, fps: Int) =
        ffiJvmCall { uniffi.lumina_ffi.startHost(bindAddr, certPath, fps.toUInt()) }

    fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int) = ffiJvmCall {
        require(maxWidth > 0 && maxHeight > 0 && bitrateKbps > 0 && maxFps > 0)
        uniffi.lumina_ffi.configureHostVideo(codec, maxWidth.toUInt(), maxHeight.toUInt(), bitrateKbps.toUInt(), maxFps.toUInt())
    }

    fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String = ffiJvmCall {
        require(lifetimeSeconds in 1..3600)
        uniffi.lumina_ffi.createHostInvitation(lifetimeSeconds.toUInt(), permissions)
    }
    fun hostRelayAuthorization(sessionToken: String): String = ffiJvmCall { uniffi.lumina_ffi.hostRelayAuthorization(sessionToken) }
    fun revokeHostInvitation() = ffiJvmCall { uniffi.lumina_ffi.revokeHostInvitation() }

    fun setHostInputCallback(callback: uniffi.lumina_ffi.HostInputCallback) =
        ffiJvmCall { uniffi.lumina_ffi.setHostInputCallback(callback) }

    fun stopHost() = ffiJvmCall { uniffi.lumina_ffi.stopHost() }

    fun hostTakeKeyframeRequest(): Boolean = ffiJvmCall { uniffi.lumina_ffi.hostTakeKeyframeRequest() }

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

    suspend fun openRdpSession(config: uniffi.lumina_ffi.LuminaRdpConnectConfig): OwnedRdpSession {
        val attempt = uniffi.lumina_ffi.RdpConnectAttempt()
        val session = runCancellableRdpConnect(attempt::cancel) { ffiJvmCall { attempt.connect(config) } }
        return object : OwnedRdpSession {
            override fun close() = session.disconnect()

            override fun desktop(): RdpDesktop = ffiJvmCall {
                val desktop = session.desktop()
                RdpDesktop(desktop.width.toInt(), desktop.height.toInt(), desktop.name, desktop.displays.map { it.toRdpDisplay() })
            }

            override fun requestFrame() = ffiJvmCall { session.requestFrame() }

            override fun poll(): VideoFrame? = ffiJvmCall { session.poll()?.let(::toVideoFrame) }

            override fun sendPointer(x: Int, y: Int, buttonMask: Int) = ffiJvmCall {
                session.sendPointer(x.toUShort(), y.toUShort(), buttonMask.toUByte())
            }

            override fun sendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) = ffiJvmCall {
                session.sendWheel(x.toUShort(), y.toUShort(), deltaX, deltaY)
            }

            override fun sendKey(keyCode: Int, pressed: Boolean) = ffiJvmCall { session.sendKey(keyCode.toUInt(), pressed) }

            override fun sendText(text: String) = ffiJvmCall { session.sendText(text) }

            override fun sendClipboardText(text: String) = ffiJvmCall { session.sendClipboardText(text) }

            override fun sendClipboardImage(data: ByteArray, mimeType: String?) = ffiJvmCall { session.sendClipboardImage(data, mimeType) }

            override fun requestRemoteClipboard() = ffiJvmCall { session.requestRemoteClipboard() }

            override fun pollClipboardText(): String? = ffiJvmCall { session.pollClipboardText() }

            override fun pollClipboardImage(): ByteArray? = ffiJvmCall { session.pollClipboardImage() }

            override fun shareListDirectory(path: String): RustSftpListing = ffiJvmCall {
                session.shareListDirectory(path).toRdpShareListing()
            }

            override fun shareReadBytes(remotePath: String, maxBytes: Long): ByteArray = ffiJvmCall {
                session.shareReadBytes(remotePath, maxBytes.toULong())
            }

            override fun shareWriteBytes(data: ByteArray, remotePath: String): Long = ffiJvmCall {
                session.shareWriteBytes(data, remotePath).toLong()
            }

            override fun shareUploadLocal(localPath: String, remotePath: String): Long = ffiJvmCall {
                session.shareUploadLocal(localPath, remotePath).toLong()
            }

            override fun shareDownload(remotePath: String, localPath: String): Long = ffiJvmCall {
                session.shareDownload(remotePath, localPath).toLong()
            }

            override fun receiveFile(path: String, fileName: String, localPath: String): NativeDownloadReceipt = ffiJvmCall {
                session.receiveFile(path, fileName, localPath).toDownloadReceipt()
            }

            override fun sftpOpen(config: VncSshConfig) = ffiJvmCall { session.sftpOpen(config.toVncSshConfig()) }

            override fun sftpClose() = session.sftpClose()

            override fun sftpIsOpen(): Boolean = session.sftpIsOpen()

            override fun sftpList(path: String): RustSftpListing = ffiJvmCall { session.sftpList(path).toVncSftpListing() }

            override fun sftpDownload(remotePath: String, localPath: String): Long = ffiJvmCall {
                session.sftpDownload(remotePath, localPath).toLong()
            }

            override fun sftpUpload(localPath: String, remotePath: String): Long = ffiJvmCall {
                session.sftpUpload(localPath, remotePath).toLong()
            }
        }
    }

    private fun uniffi.lumina_ffi.LuminaRdpDisplay.toRdpDisplay() =
        RustRdpDisplay(index.toInt(), width.toInt(), height.toInt(), name, primary)

    private fun uniffi.lumina_ffi.LuminaRdpShareListing.toRdpShareListing() = RustSftpListing(
        currentPath,
        parentPath,
        entries.map { RustSftpEntry(it.name, it.path, it.isDir, it.sizeBytes.toLong()) },
    )

    private fun uniffi.lumina_ffi.LuminaDownloadReceipt.toDownloadReceipt() = NativeDownloadReceipt(bytes.toLong(), completionToken)

    fun openVncSession(config: LuminaVncConnectConfig): OwnedVncSession {
        val session = ffiJvmCall { uniffi.lumina_ffi.NativeVncSession.open(config) }
        return object : OwnedVncSession {
            override fun close() = session.disconnect()

            override fun desktop(): VncDesktop = ffiJvmCall {
                val desktop = session.desktop()
                VncDesktop(desktop.width.toInt(), desktop.height.toInt(), desktop.name, desktop.displays.map { it.toVncDisplay() })
            }

            override fun selectDisplay(index: Int) = ffiJvmCall { session.selectDisplay(index.toUInt()) }

            override fun poll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): OwnedVncFrame? = ffiJvmCall {
                session.poll(vncClipboardCallback(onClipboard, onClipboardImage))?.let {
                    OwnedVncFrame(toVideoFrame(it.picture), it.viewportRevision)
                }
            }

            override fun cursorChange(): RustVncCursor? = ffiJvmCall { session.cursorChange()?.toVncCursor() }

            override fun sendPointer(x: Int, y: Int, buttonMask: Int, viewportRevision: ULong) = ffiJvmCall {
                session.sendPointer(x.toUShort(), y.toUShort(), buttonMask.toUByte(), viewportRevision)
            }

            override fun sendKey(keySym: Int, pressed: Boolean, viewportRevision: ULong) = ffiJvmCall {
                session.sendKey(keySym.toUInt(), pressed, viewportRevision)
            }

            override fun sendClipboard(text: String) = ffiJvmCall { session.sendClipboard(text) }

            override fun sendClipboardImage(data: ByteArray, mimeType: String?) = ffiJvmCall { session.sendClipboardImage(data, mimeType) }

            override fun sftpOpen(config: VncSshConfig) = ffiJvmCall { session.sftpOpen(config.toVncSshConfig()) }

            override fun sftpIsOpen(): Boolean = session.sftpIsOpen()

            override fun sftpList(path: String): RustSftpListing = ffiJvmCall { session.sftpList(path).toVncSftpListing() }

            override fun receiveFile(remotePath: String, fileName: String, localPath: String): NativeDownloadReceipt = ffiJvmCall {
                session.sftpReceive(remotePath, fileName, localPath).toDownloadReceipt()
            }

            override fun sftpUpload(localPath: String, remotePath: String): Long = ffiJvmCall {
                session.sftpUpload(localPath, remotePath).toLong()
            }

            override fun sftpUploadBytes(data: ByteArray, remotePath: String): Long = ffiJvmCall {
                session.sftpUploadBytes(data, remotePath).toLong()
            }

            override fun sftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? = ffiJvmCall {
                session.sftpReadBytes(remotePath, maxBytes.toULong())
            }

            override fun sshExec(command: String): RustSshExecResult = ffiJvmCall {
                val result = session.sshExec(command)
                RustSshExecResult(result.exitCode, result.output)
            }
        }
    }

    private fun LuminaDisplay.toVncDisplay() = RustVncDisplay(index.toInt(), width.toInt(), height.toInt(), name, primary)

    private fun uniffi.lumina_ffi.LuminaVncCursor.toVncCursor() =
        RustVncCursor(width.toInt(), height.toInt(), hotspotX.toInt(), hotspotY.toInt(), rgba)

    private fun VncSshConfig.toVncSshConfig() = LuminaVncSshConfig(
        host,
        port.toUShort(),
        username,
        password,
        privateKeyPath,
        hostKeyFingerprint,
        remoteHost,
        remotePort.toUShort().takeIf {
            remotePort >
                0
        },
    )

    private fun uniffi.lumina_ffi.LuminaSftpListing.toVncSftpListing() = RustSftpListing(
        currentPath,
        parentPath,
        entries.map { RustSftpEntry(it.name, it.path, it.isDir, it.sizeBytes.toLong()) },
    )

    private fun vncClipboardCallback(onText: (String) -> Unit, image: (ByteArray) -> Unit) = object : LuminaVncClipboardCallback {
        override fun onClipboard(text: String) = NativeCallbackFailures.guard("LuminaVncClipboardCallback.onClipboard") { onText(text) }

        override fun onClipboardImage(mimeType: String, data: ByteArray) =
            NativeCallbackFailures.guard("LuminaVncClipboardCallback.onClipboardImage") {
                if (data.isNotEmpty()) image(data)
            }
    }

    fun certFingerprint(certPath: String): String = ffiJvmCall { uniffi.lumina_ffi.certFingerprintFromPath(certPath) }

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
            truncated = listing.truncated,
            folderTransfer = listing.folderTransfer?.let {
                com.lumina.engine.protocol.FolderTransferCapability(it.version.toInt(), it.download, it.upload)
            },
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
