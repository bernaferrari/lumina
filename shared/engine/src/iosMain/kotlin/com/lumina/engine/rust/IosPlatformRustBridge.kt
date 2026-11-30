@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.rust

import com.lumina.engine.platform.OwnedVncFrame
import com.lumina.engine.platform.OwnedVncSession
import com.lumina.engine.platform.RdpConnectOptions
import com.lumina.engine.platform.RustDiscoveredHost
import com.lumina.engine.platform.RustRdpDisplay
import com.lumina.engine.platform.RustSshExecResult
import com.lumina.engine.platform.RustVncDisplay
import com.lumina.engine.platform.VncConnectOptions
import com.lumina.engine.platform.VncDesktop
import com.lumina.engine.platform.VncSshConfig
import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.*
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaVncClipboardDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.create
import platform.darwin.NSObject
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
internal object IosPlatformRustBridge {
    private val bridge = LuminaFfiBridge.shared()

    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosFfiInterop.runResult("mdnsDiscoverHosts") { errorPtr ->
        bridge
            .mdnsDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)
            ?.filterIsInstance<Map<*, *>>()
            ?.map(::toDiscoveredHost)
    }

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosFfiInterop.runResult("vncDiscoverHosts") { errorPtr ->
        bridge
            .vncDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)
            ?.filterIsInstance<Map<*, *>>()
            ?.map(::toDiscoveredHost)
    }

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosFfiInterop.runBool("mdnsAdvertise") { errorPtr ->
            bridge.mdnsAdvertiseWithHostId(hostId, name, port.toUShort(), platform, errorPtr)
        }
    }

    fun mdnsStopAdvertising() {
        IosFfiInterop.runBool("mdnsStopAdvertising") { errorPtr ->
            bridge.mdnsStopAdvertisingAndReturnError(errorPtr)
        }
    }

    fun vncConnect(endpoint: String, password: String?) {
        IosFfiInterop.runBool("vncConnect") { errorPtr ->
            bridge.vncConnectWithEndpoint(endpoint, password, errorPtr)
        }
    }

    fun vncConnectConfig(options: VncConnectOptions, bridge: LuminaFfiBridge = this.bridge, owned: Boolean = false) {
        IosFfiInterop.runBool("vncConnectConfig") { errorPtr ->
            bridge.vncConnectWithConfigWithEndpoint(
                options.endpoint, options.password, options.username, options.authMode,
                options.sshTunnel?.host, options.sshTunnel?.port?.toUInt() ?: 0u, options.sshTunnel?.username,
                options.sshTunnel?.password, options.sshTunnel?.privateKeyPath,
                options.sshTunnel?.hostKeyFingerprint, options.sshTunnel?.remoteHost,
                options.sshTunnel?.remotePort?.toUInt() ?: 0u, options.useTls, options.pinnedFingerprint, owned, errorPtr,
            )
        }
    }

    internal fun openVncSession(options: VncConnectOptions): OwnedVncSession {
        val session = LuminaFfiBridge.newViewerBridge()
        vncConnectConfig(options, session, owned = true)
        return object : OwnedVncSession {
            override fun close() = session.vncDisconnect()
            override fun desktop() = VncDesktop(
                width = vncWidth(session),
                height = vncHeight(session),
                name = vncDesktopName(session),
                displays = vncListDisplays(session),
            )
            override fun selectDisplay(index: Int) = vncSelectDisplay(index, session)
            override fun poll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): OwnedVncFrame? =
                readVncFrame(onClipboard, onClipboardImage, session)?.let { values ->
                    val revision = (values["viewportRevision"] as? Number)?.toLong()?.toULong()
                        ?: error("The VNC frame has no viewport revision")
                    OwnedVncFrame(toVideoFrame(values), revision)
                }
            override fun cursorChange() = vncCursorRgba(session)
            override fun sendPointer(x: Int, y: Int, buttonMask: Int, viewportRevision: ULong) =
                vncSendPointer(x, y, buttonMask, session, viewportRevision)
            override fun sendKey(keySym: Int, pressed: Boolean, viewportRevision: ULong) =
                vncSendKey(keySym, pressed, session, viewportRevision)
            override fun sendClipboard(text: String) = vncSendClipboard(text, session)
            override fun sendClipboardImage(data: ByteArray, mimeType: String?) = vncSendClipboardImage(data, mimeType, session)
            override fun sftpOpen(config: VncSshConfig) = vncSftpOpen(config, session)
            override fun sftpIsOpen() = vncSftpIsOpen(session)
            override fun sftpList(path: String) = vncSftpList(path, session)
            override fun receiveFile(remotePath: String, fileName: String, localPath: String): NativeDownloadReceipt =
                IosFfiInterop.runResult("vncReceiveFile") { errorPtr ->
                    session.vncReceiveFileWithRemotePath(remotePath, fileName, localPath, errorPtr)?.let(::toDownloadReceipt)
                }
            override fun sftpUpload(localPath: String, remotePath: String) = vncSftpUpload(localPath, remotePath, session)
            override fun sftpUploadBytes(data: ByteArray, remotePath: String) = vncSftpUploadBytes(data, remotePath, session)
            override fun sftpReadBytes(remotePath: String, maxBytes: Long) = vncSftpReadBytes(remotePath, maxBytes, session)
            override fun sshExec(command: String) = vncSshExec(command, session)
        }
    }

    fun vncSessionToken(): ULong = IosFfiInterop.runResult("vncSessionToken") { errorPtr ->
        bridge.vncSessionTokenAndReturnError(errorPtr)?.unsignedLongLongValue
    }

    fun vncDisconnectForSession(generation: ULong) = IosFfiInterop.runBool("vncDisconnectForSession") { errorPtr ->
        bridge.vncDisconnectForSessionWithGeneration(generation, errorPtr)
    }

    fun vncDisconnect() {
        bridge.vncDisconnect()
    }

    fun vncWidth(bridge: LuminaFfiBridge = this.bridge): Int = IosFfiInterop.runResult("vncWidth") { errorPtr ->
        bridge.vncWidthAndReturnError(errorPtr)?.intValue
    }

    fun vncHeight(bridge: LuminaFfiBridge = this.bridge): Int = IosFfiInterop.runResult("vncHeight") { errorPtr ->
        bridge.vncHeightAndReturnError(errorPtr)?.intValue
    }

    fun vncDesktopName(bridge: LuminaFfiBridge = this.bridge): String = IosFfiInterop.runResult("vncDesktopName") { errorPtr ->
        bridge.vncDesktopNameAndReturnError(errorPtr)
    }

    fun vncListDisplays(bridge: LuminaFfiBridge = this.bridge): List<RustVncDisplay> =
        IosFfiInterop.runResult("vncListDisplays") { errorPtr ->
            bridge
                .vncListDisplaysAndReturnError(errorPtr)
                ?.filterIsInstance<Map<*, *>>()
                ?.mapIndexed { index, dict ->
                    RustVncDisplay(
                        index = (dict["index"] as? Number)?.toInt() ?: index,
                        width = (dict["width"] as? Number)?.toInt() ?: 0,
                        height = (dict["height"] as? Number)?.toInt() ?: 0,
                        name = dict["name"] as? String ?: "Display",
                        primary = dict["primary"] as? Boolean ?: false,
                    )
                }
        }

    fun vncSelectDisplay(index: Int, bridge: LuminaFfiBridge = this.bridge) {
        IosFfiInterop.runBool("vncSelectDisplay") { errorPtr ->
            bridge.vncSelectDisplayWithIndex(index.toUInt(), errorPtr)
        }
    }

    fun vncRequestFrame() {
        IosFfiInterop.runBool("vncRequestFrame") { errorPtr ->
            bridge.vncRequestFrameAndReturnError(errorPtr)
        }
    }

    fun vncPoll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit = {}): VideoFrame? =
        readVncFrame(onClipboard, onClipboardImage, bridge)?.let(::toVideoFrame)

    private fun readVncFrame(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit, bridge: LuminaFfiBridge): Map<*, *>? =
        IosFfiInterop.runOptional("vncPoll") { errorPtr ->
            bridge
                .vncPollWithClipboardDelegateWithClipboardDelegate(
                    clipboardDelegate =
                    object : NSObject(), LuminaVncClipboardDelegateProtocol {
                        override fun onClipboardWithText(text: String) {
                            onClipboard(text)
                        }

                        override fun onClipboardImageWithMimeType(mimeType: String, data: NSData) {
                            if (data.length > 0u) {
                                onClipboardImage(data.toByteArray())
                            }
                        }
                    },
                    errorPtr,
                )
        }

    fun vncCursorRgba(bridge: LuminaFfiBridge = this.bridge): com.lumina.engine.platform.RustVncCursor? =
        IosFfiInterop.runOptional("vncCursorRgba") { errorPtr ->
            bridge.vncCursorRgbaAndReturnError(errorPtr)?.let(::toVncCursor)
        }

    fun vncSendPointer(x: Int, y: Int, buttonMask: Int, bridge: LuminaFfiBridge = this.bridge, viewportRevision: ULong = 0uL) {
        IosFfiInterop.runBool("vncSendPointer") { errorPtr ->
            bridge.vncSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), viewportRevision, errorPtr)
        }
    }

    fun vncSendKey(keySym: Int, pressed: Boolean, bridge: LuminaFfiBridge = this.bridge, viewportRevision: ULong = 0uL) {
        IosFfiInterop.runBool("vncSendKey") { errorPtr ->
            bridge.vncSendKeyWithKeySym(keySym.toUInt(), pressed, viewportRevision, errorPtr)
        }
    }

    fun vncSendClipboard(text: String, bridge: LuminaFfiBridge = this.bridge) {
        IosFfiInterop.runBool("vncSendClipboard") { errorPtr ->
            bridge.vncSendClipboardWithText(text, errorPtr)
        }
    }

    fun vncSendClipboardImage(data: ByteArray, mimeType: String?, bridge: LuminaFfiBridge = this.bridge) {
        IosFfiInterop.runBool("vncSendClipboardImage") { errorPtr ->
            bridge.vncSendClipboardImageWithData(data.toNSData(), mimeType, errorPtr)
        }
    }

    fun vncSftpOpen(config: com.lumina.engine.platform.VncSshConfig, bridge: LuminaFfiBridge = this.bridge) {
        IosFfiInterop.runBool("vncSftpOpen") { errorPtr ->
            bridge.vncSftpOpenWithConfigWithHost(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                hostKeyFingerprint = config.hostKeyFingerprint,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUInt().takeIf { config.remotePort > 0 } ?: 0u,
                errorPtr,
            )
        }
    }

    fun vncSftpClose() {
        bridge.vncSftpClose()
    }

    fun vncSftpIsOpen(bridge: LuminaFfiBridge = this.bridge): Boolean = bridge.vncSftpIsOpen()

    fun vncSftpList(path: String, bridge: LuminaFfiBridge = this.bridge): com.lumina.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("vncSftpList") { errorPtr ->
            bridge.vncSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
        }

    fun vncSftpDownload(remotePath: String, localPath: String, bridge: LuminaFfiBridge = this.bridge): Long =
        IosFfiInterop.runResult("vncSftpDownload") { errorPtr ->
            bridge.vncSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        }

    fun vncSftpUpload(localPath: String, remotePath: String, bridge: LuminaFfiBridge = this.bridge): Long =
        IosFfiInterop.runResult("vncSftpUpload") { errorPtr ->
            bridge.vncSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        }

    fun vncSftpUploadBytes(data: ByteArray, remotePath: String, bridge: LuminaFfiBridge = this.bridge): Long =
        IosFfiInterop.runResult("vncSftpUploadBytes") { errorPtr ->
            bridge.vncSftpUploadBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
        }

    fun vncSftpReadBytes(remotePath: String, maxBytes: Long, bridge: LuminaFfiBridge = this.bridge): ByteArray? =
        IosFfiInterop.runOptional("vncSftpReadBytes") { errorPtr ->
            bridge.vncSftpReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
        }

    fun vncSshExec(command: String, bridge: LuminaFfiBridge = this.bridge): RustSshExecResult =
        IosFfiInterop.runResult("vncSshExec") { errorPtr ->
            bridge.vncSshExecWithCommand(command, errorPtr)?.let { dict ->
                RustSshExecResult(
                    exitCode = (dict["exitCode"] as? Number)?.toInt() ?: -1,
                    output = dict["output"] as? String ?: "",
                )
            }
        }

    suspend fun rdpConnectConfig(options: RdpConnectOptions): ULong {
        val attempt = lumina_ffi.LuminaRdpAttempt()
        return runCancellableRdpConnect(attempt::cancel) {
            IosFfiInterop.runResult("rdpConnectConfig") { errorPtr ->
                attempt.connectWithHost(
                    options.host, options.port.toUShort(), options.username,
                    options.password, options.domain, options.width.toUShort(), options.height.toUShort(),
                    options.pinnedFingerprint, errorPtr,
                )?.unsignedLongLongValue
            }
        }
    }

    fun rdpSessionToken(): ULong = IosFfiInterop.runResult("rdpSessionToken") { errorPtr ->
        bridge.rdpSessionTokenAndReturnError(errorPtr)?.unsignedLongLongValue
    }

    fun rdpDisconnectForSession(generation: ULong) = IosFfiInterop.runBool("rdpDisconnectForSession") { errorPtr ->
        bridge.rdpDisconnectForSessionWithGeneration(generation, errorPtr)
    }

    fun rdpWidth(): Int = IosFfiInterop.runResult("rdpWidth") { errorPtr ->
        bridge.rdpWidthAndReturnError(errorPtr)?.intValue
    }

    fun rdpHeight(): Int = IosFfiInterop.runResult("rdpHeight") { errorPtr ->
        bridge.rdpHeightAndReturnError(errorPtr)?.intValue
    }

    fun rdpDesktopName(): String = IosFfiInterop.runResult("rdpDesktopName") { errorPtr ->
        bridge.rdpDesktopNameAndReturnError(errorPtr)
    }

    fun rdpRequestFrame() {
        IosFfiInterop.runBool("rdpRequestFrame") { errorPtr ->
            bridge.rdpRequestFrameAndReturnError(errorPtr)
        }
    }

    fun rdpPoll(): VideoFrame? = IosFfiInterop.runOptional("rdpPoll") { errorPtr ->
        bridge.rdpPollAndReturnError(errorPtr)?.let(::toVideoFrame)
    }

    fun rdpSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosFfiInterop.runBool("rdpSendPointer") { errorPtr ->
            bridge.rdpSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), errorPtr)
        }
    }

    fun rdpSendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) {
        IosFfiInterop.runBool("rdpSendWheel") { errorPtr ->
            bridge.rdpSendWheelWithX(x.toUShort(), y.toUShort(), deltaX, deltaY, errorPtr)
        }
    }

    fun rdpSendText(text: String) {
        IosFfiInterop.runBool("rdpSendText") { errorPtr ->
            bridge.rdpSendTextWithText(text, errorPtr)
        }
    }

    fun rdpSendKey(keyCode: Int, pressed: Boolean) {
        IosFfiInterop.runBool("rdpSendKey") { errorPtr ->
            bridge.rdpSendKeyWithKeyCode(keyCode.toUInt(), pressed, errorPtr)
        }
    }

    fun rdpListDisplays(): List<RustRdpDisplay> = IosFfiInterop.runResult("rdpListDisplays") { errorPtr ->
        bridge
            .rdpListDisplaysAndReturnError(errorPtr)
            ?.filterIsInstance<Map<*, *>>()
            ?.mapIndexed { index, dict ->
                RustRdpDisplay(
                    index = (dict["index"] as? Number)?.toInt() ?: index,
                    width = (dict["width"] as? Number)?.toInt() ?: 0,
                    height = (dict["height"] as? Number)?.toInt() ?: 0,
                    name = dict["name"] as? String ?: "Display",
                    primary = dict["primary"] as? Boolean ?: false,
                )
            }
    }

    fun rdpSelectDisplay(index: Int) {
        IosFfiInterop.runBool("rdpSelectDisplay") { errorPtr ->
            bridge.rdpSelectDisplayWithIndex(index.toUInt(), errorPtr)
        }
    }

    fun rdpSendClipboardText(text: String) {
        IosFfiInterop.runBool("rdpSendClipboardText") { errorPtr ->
            bridge.rdpSendClipboardTextWithText(text, errorPtr)
        }
    }

    fun rdpSendClipboardImage(data: ByteArray, mimeType: String?) {
        IosFfiInterop.runBool("rdpSendClipboardImage") { errorPtr ->
            bridge.rdpSendClipboardImageWithData(
                data.toNSData(),
                mimeType = mimeType,
                errorPtr,
            )
        }
    }

    fun rdpRequestRemoteClipboard() {
        IosFfiInterop.runBool("rdpRequestRemoteClipboard") { errorPtr ->
            bridge.rdpRequestRemoteClipboardAndReturnError(errorPtr)
        }
    }

    fun rdpPollClipboardText(): String? = IosFfiInterop.runOptional("rdpPollClipboardText") { errorPtr ->
        bridge.rdpPollClipboardTextAndReturnError(errorPtr)
    }

    fun rdpPollClipboardImage(): ByteArray? = IosFfiInterop.runOptional("rdpPollClipboardImage") { errorPtr ->
        bridge.rdpPollClipboardImageAndReturnError(errorPtr)?.toByteArray()
    }

    fun rdpPollAudioPcm(): List<ByteArray> = IosFfiInterop.runResult("rdpPollAudioPcm") { errorPtr ->
        bridge
            .rdpPollAudioPcmAndReturnError(errorPtr)
            ?.filterIsInstance<NSData>()
            ?.map { it.toByteArray() }
    }

    fun rdpShareListDirectory(path: String): com.lumina.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("rdpShareListDirectory") { errorPtr ->
            bridge.rdpShareListDirectoryWithPath(path, errorPtr)?.let(::toSftpListing)
        }

    fun rdpShareReadBytes(remotePath: String, maxBytes: Long): ByteArray = IosFfiInterop.runResult("rdpShareReadBytes") { errorPtr ->
        bridge.rdpShareReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
    }

    fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long = IosFfiInterop.runResult("rdpShareWriteBytes") { errorPtr ->
        bridge.rdpShareWriteBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
    }

    fun rdpShareUploadLocal(localPath: String, remotePath: String): Long = IosFfiInterop.runResult("rdpShareUploadLocal") { errorPtr ->
        bridge.rdpShareUploadLocalWithLocalPath(localPath, remotePath, errorPtr)?.longValue
    }

    fun rdpReceiveFile(generation: ULong, path: String, fileName: String, localPath: String): NativeDownloadReceipt =
        IosFfiInterop.runResult("rdpReceiveFile") { errorPtr ->
            bridge.rdpReceiveFileWithGeneration(generation, path, fileName, localPath, errorPtr)?.let(::toDownloadReceipt)
        }

    private fun toDownloadReceipt(dict: Map<*, *>): NativeDownloadReceipt? {
        val bytes = (dict["bytes"] as? Number)?.toLong() ?: return null
        return NativeDownloadReceipt(bytes, dict["completionToken"] as? String)
    }

    fun rdpShareDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("rdpShareDownload") { errorPtr ->
        bridge.rdpShareDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
    }

    fun rdpSftpOpenOwned(generation: ULong, config: com.lumina.engine.platform.VncSshConfig) {
        IosFfiInterop.runBool("rdpSftpOpen") { errorPtr ->
            bridge.rdpSftpOpenWithConfigWithHost(
                generation = generation,
                host = config.host,
                port = config.port.toUInt(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                hostKeyFingerprint = config.hostKeyFingerprint,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUInt(),
                error = errorPtr,
            )
        }
    }

    fun rdpSftpClose() {
        bridge.rdpSftpClose()
    }

    fun rdpSftpIsOpenOwned(generation: ULong): Boolean = bridge.rdpSftpIsOpenOwned(generation)

    fun rdpSftpListOwned(generation: ULong, path: String): com.lumina.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("rdpSftpList") { errorPtr ->
            bridge.rdpSftpListWithPath(path, generation, errorPtr)?.let(::toSftpListing)
        }

    fun rdpSftpDownloadOwned(generation: ULong, remotePath: String, localPath: String): Long =
        IosFfiInterop.runResult("rdpSftpDownload") { errorPtr ->
            bridge.rdpSftpDownloadWithRemotePath(remotePath, localPath, generation, errorPtr)?.longValue
        }

    fun rdpSftpUploadOwned(generation: ULong, localPath: String, remotePath: String): Long =
        IosFfiInterop.runResult("rdpSftpUpload") { errorPtr ->
            bridge.rdpSftpUploadWithLocalPath(localPath, remotePath, generation, errorPtr)?.longValue
        }

    private fun toSftpListing(dict: Map<*, *>): com.lumina.engine.platform.RustSftpListing {
        val entries =
            (dict["entries"] as? List<*>)?.mapNotNull { item ->
                val entry = item as? Map<*, *> ?: return@mapNotNull null
                com.lumina.engine.platform.RustSftpEntry(
                    name = entry["name"] as? String ?: "",
                    path = entry["path"] as? String ?: "",
                    isDirectory = entry["isDirectory"] as? Boolean ?: false,
                    sizeBytes = (entry["sizeBytes"] as? Number)?.toLong() ?: 0L,
                )
            } ?: emptyList()
        return com.lumina.engine.platform.RustSftpListing(
            currentPath = dict["currentPath"] as? String ?: "",
            parentPath = dict["parentPath"] as? String,
            entries = entries,
        )
    }

    private fun toVncCursor(dict: Map<*, *>): com.lumina.engine.platform.RustVncCursor {
        val data = dict["rgba"] as NSData
        return com.lumina.engine.platform.RustVncCursor(
            width = (dict["width"] as? Number)?.toInt() ?: 0,
            height = (dict["height"] as? Number)?.toInt() ?: 0,
            hotspotX = (dict["hotspotX"] as? Number)?.toInt() ?: 0,
            hotspotY = (dict["hotspotY"] as? Number)?.toInt() ?: 0,
            rgba = data.toByteArray(),
        )
    }

    private fun toDiscoveredHost(dict: Map<*, *>): RustDiscoveredHost = RustDiscoveredHost(
        id = dict["id"] as? String ?: "",
        name = dict["name"] as? String ?: "",
        address = dict["address"] as? String ?: "",
        port = (dict["port"] as? Number)?.toInt() ?: 0,
        platform = dict["platform"] as? String ?: "ios",
    )

    private fun toVideoFrame(dict: Map<*, *>): VideoFrame {
        val data = dict["data"] as NSData
        return VideoFrame(
            width = (dict["width"] as? Number)?.toInt() ?: 0,
            height = (dict["height"] as? Number)?.toInt() ?: 0,
            timestampUs = (dict["timestampUs"] as? Number)?.toLong() ?: 0L,
            data = data.toByteArray(),
            stride = (dict["stride"] as? Number)?.toInt() ?: 0,
        )
    }

    private fun NSData.toByteArray(): ByteArray {
        val length = this.length.toInt()
        if (length == 0) return ByteArray(0)
        return ByteArray(length).also { bytes ->
            bytes.usePinned { pinned ->
                memcpy(pinned.addressOf(0), this.bytes, length.toULong())
            }
        }
    }

    private fun ByteArray.toNSData(): NSData = if (isEmpty()) {
        NSData.create(bytes = null, length = 0u)
    } else {
        usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
        }
    }
}
