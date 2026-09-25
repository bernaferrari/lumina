@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.rust

import com.lumina.engine.platform.RdpConnectOptions
import com.lumina.engine.platform.RustDiscoveredHost
import com.lumina.engine.platform.RustRdpDisplay
import com.lumina.engine.platform.RustSshExecResult
import com.lumina.engine.platform.RustVncDisplay
import com.lumina.engine.platform.VncConnectOptions
import com.lumina.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaFileTransferDelegateProtocol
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

    fun vncConnectConfig(options: VncConnectOptions) {
        IosFfiInterop.runBool("vncConnectConfig") { errorPtr ->
            bridge.vncConnectWithConfigWithEndpoint(
                options.endpoint, options.password, options.username, options.authMode,
                options.sshTunnel?.host, options.sshTunnel?.port?.toUInt() ?: 0u, options.sshTunnel?.username,
                options.sshTunnel?.password, options.sshTunnel?.privateKeyPath, options.sshTunnel?.remoteHost,
                options.sshTunnel?.remotePort?.toUInt() ?: 0u, options.useTls, options.pinnedFingerprint, errorPtr,
            )
        }
    }

    fun vncDisconnect() {
        bridge.vncDisconnect()
    }

    fun vncWidth(): Int = IosFfiInterop.runResult("vncWidth") { errorPtr ->
        bridge.vncWidthAndReturnError(errorPtr)?.intValue
    }

    fun vncHeight(): Int = IosFfiInterop.runResult("vncHeight") { errorPtr ->
        bridge.vncHeightAndReturnError(errorPtr)?.intValue
    }

    fun vncDesktopName(): String = IosFfiInterop.runResult("vncDesktopName") { errorPtr ->
        bridge.vncDesktopNameAndReturnError(errorPtr)
    }

    fun vncListDisplays(): List<RustVncDisplay> = IosFfiInterop.runResult("vncListDisplays") { errorPtr ->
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

    fun vncSelectDisplay(index: Int) {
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
        IosFfiInterop.runResult("vncPoll") { errorPtr ->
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
                )?.let(::toVideoFrame)
        }

    fun vncCursorRgba(): com.lumina.engine.platform.RustVncCursor? = IosFfiInterop.runOptional("vncCursorRgba") { errorPtr ->
        bridge.vncCursorRgbaAndReturnError(errorPtr)?.let(::toVncCursor)
    }

    fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosFfiInterop.runBool("vncSendPointer") { errorPtr ->
            bridge.vncSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), errorPtr)
        }
    }

    fun vncSendKey(keySym: Int, pressed: Boolean) {
        IosFfiInterop.runBool("vncSendKey") { errorPtr ->
            bridge.vncSendKeyWithKeySym(keySym.toUInt(), pressed, errorPtr)
        }
    }

    fun vncSendClipboard(text: String) {
        IosFfiInterop.runBool("vncSendClipboard") { errorPtr ->
            bridge.vncSendClipboardWithText(text, errorPtr)
        }
    }

    fun vncSendClipboardImage(data: ByteArray, mimeType: String?) {
        IosFfiInterop.runBool("vncSendClipboardImage") { errorPtr ->
            bridge.vncSendClipboardImageWithData(data.toNSData(), mimeType, errorPtr)
        }
    }

    fun vncFileChannelOpen(hostAddr: String, certPath: String, credential: String?) {
        IosFfiInterop.runBool("vncFileChannelOpen") { errorPtr ->
            bridge.vncFileChannelOpenWithHostAddr(hostAddr, certPath, credential, errorPtr)
        }
    }

    fun vncFileChannelClose() {
        bridge.vncFileChannelClose()
    }

    fun vncFileChannelIsOpen(): Boolean = bridge.vncFileChannelIsOpen()

    fun vncFileChannelSetIncomingDirectory(path: String) {
        bridge.vncFileChannelSetIncomingDirectoryWithPath(path)
    }

    fun vncFileChannelStartProgressPump(onProgress: (String, Long, Long) -> Unit) {
        bridge.vncFileChannelStartProgressPumpWithDelegate(
            object : NSObject(), LuminaFileTransferDelegateProtocol {
                override fun onProgressWithTransferId(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    onProgress(transferId, bytesTransferred.toLong(), totalBytes.toLong())
                }
            },
        )
    }

    fun vncStopFileProgressPump(sessionId: String) {
        // The vendored iOS framework predates vnc_stop_file_progress_pump, so
        // unregistering uses the supported re-registration API instead: swapping
        // the delegate for a no-op reaches the same observable state (no further
        // on_progress reaches the host app) and stays idempotent.
        bridge.vncFileChannelStartProgressPumpWithDelegate(
            object : NSObject(), LuminaFileTransferDelegateProtocol {
                override fun onProgressWithTransferId(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                }
            },
        )
    }

    fun vncFileChannelStartTransfer(path: String, direction: String): String =
        IosFfiInterop.runResult("vncFileChannelStartTransfer") { errorPtr ->
            bridge.vncFileChannelStartTransferWithPath(path, direction, errorPtr)
        }

    fun vncFileChannelRequestDownload(remotePath: String): String = IosFfiInterop.runResult("vncFileChannelRequestDownload") { errorPtr ->
        bridge.vncFileChannelRequestDownloadWithPath(remotePath, errorPtr)
    }

    fun vncSftpOpen(config: com.lumina.engine.platform.VncSshConfig) {
        IosFfiInterop.runBool("vncSftpOpen") { errorPtr ->
            bridge.vncSftpOpenWithConfigWithHost(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUInt().takeIf { config.remotePort > 0 } ?: 0u,
                errorPtr,
            )
        }
    }

    fun vncSftpClose() {
        bridge.vncSftpClose()
    }

    fun vncSftpIsOpen(): Boolean = bridge.vncSftpIsOpen()

    fun vncSftpList(path: String): com.lumina.engine.platform.RustSftpListing = IosFfiInterop.runResult("vncSftpList") { errorPtr ->
        bridge.vncSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
    }

    fun vncSftpDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("vncSftpDownload") { errorPtr ->
        bridge.vncSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
    }

    fun vncSftpUpload(localPath: String, remotePath: String): Long = IosFfiInterop.runResult("vncSftpUpload") { errorPtr ->
        bridge.vncSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
    }

    fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long = IosFfiInterop.runResult("vncSftpUploadBytes") { errorPtr ->
        bridge.vncSftpUploadBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
    }

    fun vncSftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? = IosFfiInterop.runOptional("vncSftpReadBytes") { errorPtr ->
        bridge.vncSftpReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
    }

    fun vncSshExec(command: String): RustSshExecResult = IosFfiInterop.runResult("vncSshExec") { errorPtr ->
        bridge.vncSshExecWithCommand(command, errorPtr)?.let { dict ->
            RustSshExecResult(
                exitCode = (dict["exitCode"] as? Number)?.toInt() ?: -1,
                output = dict["output"] as? String ?: "",
            )
        }
    }

    fun rdpConnectConfig(options: RdpConnectOptions) {
        IosFfiInterop.runBool("rdpConnectConfig") { errorPtr ->
            bridge.rdpConnectWithConfigWithHost(
                options.host, options.port.toUShort(), options.username,
                options.password, options.domain, options.width.toUShort(), options.height.toUShort(),
                options.pinnedFingerprint, errorPtr,
            )
        }
    }

    fun rdpDisconnect() {
        bridge.rdpDisconnect()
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

    fun rdpShareDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("rdpShareDownload") { errorPtr ->
        bridge.rdpShareDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
    }

    fun rdpSftpOpen(config: com.lumina.engine.platform.VncSshConfig) {
        IosFfiInterop.runBool("rdpSftpOpen") { errorPtr ->
            bridge.rdpSftpOpenWithConfigWithHost(
                host = config.host,
                port = config.port.toUInt(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUInt(),
                error = errorPtr,
            )
        }
    }

    fun rdpSftpClose() {
        bridge.rdpSftpClose()
    }

    fun rdpSftpIsOpen(): Boolean = bridge.rdpSftpIsOpen()

    fun rdpSftpList(path: String): com.lumina.engine.platform.RustSftpListing = IosFfiInterop.runResult("rdpSftpList") { errorPtr ->
        bridge.rdpSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
    }

    fun rdpSftpDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("rdpSftpDownload") { errorPtr ->
        bridge.rdpSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
    }

    fun rdpSftpUpload(localPath: String, remotePath: String): Long = IosFfiInterop.runResult("rdpSftpUpload") { errorPtr ->
        bridge.rdpSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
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
