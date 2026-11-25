package com.lumina.engine.rust

import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.platform.OwnedVncFrame
import com.lumina.engine.platform.OwnedVncSession
import com.lumina.engine.platform.RustDiscoveredHost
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

    suspend fun rdpConnectConfig(config: uniffi.lumina_ffi.LuminaRdpConnectConfig): ULong {
        val attempt = uniffi.lumina_ffi.RdpConnectAttempt()
        return runCancellableRdpConnect(attempt::cancel) { ffiJvmCall { attempt.connect(config) } }
    }

    fun rdpSessionToken(): ULong = ffiJvmCall { uniffi.lumina_ffi.rdpSessionToken().generation }

    fun rdpDisconnectForSession(generation: ULong) = ffiJvmCall {
        uniffi.lumina_ffi.rdpDisconnectForSession(uniffi.lumina_ffi.LuminaRdpSessionToken(generation))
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

    fun rdpSendText(text: String) = ffiJvmCall { uniffi.lumina_ffi.rdpSendText(text) }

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

    fun rdpReceiveFile(generation: ULong, path: String, fileName: String, localPath: String): NativeDownloadReceipt =
        ffiJvmCall { uniffi.lumina_ffi.rdpReceiveFile(generation, path, fileName, localPath).toDownloadReceipt() }

    private fun uniffi.lumina_ffi.LuminaDownloadReceipt.toDownloadReceipt() = NativeDownloadReceipt(bytes.toLong(), completionToken)

    fun rdpShareDownload(remotePath: String, localPath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpShareDownload(remotePath, localPath).toLong() }

    fun rdpSftpOpenOwned(generation: ULong, config: com.lumina.engine.platform.VncSshConfig) = ffiJvmCall {
        uniffi.lumina_ffi.rdpSftpOpenOwned(
            generation,
            LuminaVncSshConfig(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                hostKeyFingerprint = config.hostKeyFingerprint,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUShort().takeIf { config.remotePort > 0 },
            ),
        )
    }

    fun rdpSftpClose() {
        uniffi.lumina_ffi.rdpSftpClose()
    }

    fun rdpSftpIsOpenOwned(generation: ULong): Boolean = uniffi.lumina_ffi.rdpSftpIsOpenOwned(generation)

    fun rdpSftpListOwned(generation: ULong, path: String): com.lumina.engine.platform.RustSftpListing = ffiJvmCall {
        val listing = uniffi.lumina_ffi.rdpSftpListOwned(generation, path)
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

    fun rdpSftpDownloadOwned(generation: ULong, remotePath: String, localPath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpSftpDownloadOwned(generation, remotePath, localPath).toLong() }

    fun rdpSftpUploadOwned(generation: ULong, localPath: String, remotePath: String): Long =
        ffiJvmCall { uniffi.lumina_ffi.rdpSftpUploadOwned(generation, localPath, remotePath).toLong() }

    fun vncConnect(endpoint: String, password: String?) = ffiJvmCall { uniffi.lumina_ffi.vncConnect(endpoint, password) }

    fun vncConnectConfig(config: LuminaVncConnectConfig) = ffiJvmCall { uniffi.lumina_ffi.vncConnectConfig(config) }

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

    fun vncSessionToken(): ULong = ffiJvmCall { uniffi.lumina_ffi.vncSessionToken().generation }

    fun vncDisconnectForSession(generation: ULong) = ffiJvmCall {
        uniffi.lumina_ffi.vncDisconnectForSession(uniffi.lumina_ffi.LuminaVncSessionToken(generation))
    }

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
                    override fun onClipboard(text: String) = NativeCallbackFailures.guard("LuminaVncClipboardCallback.onClipboard") {
                        onClipboard(text)
                    }

                    override fun onClipboardImage(mimeType: String, data: ByteArray) =
                        NativeCallbackFailures.guard("LuminaVncClipboardCallback.onClipboardImage") {
                            if (data.isNotEmpty()) {
                                onClipboardImage(data)
                            }
                        }
                },
            )?.let(::toVideoFrame)
    }

    fun vncCursorRgba(): com.lumina.engine.platform.RustVncCursor? = ffiJvmCall {
        uniffi.lumina_ffi.vncTakeCursorChange()?.let { cursor ->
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

    fun vncSftpOpen(config: com.lumina.engine.platform.VncSshConfig) = ffiJvmCall {
        uniffi.lumina_ffi.vncSftpOpen(
            LuminaVncSshConfig(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                hostKeyFingerprint = config.hostKeyFingerprint,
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
