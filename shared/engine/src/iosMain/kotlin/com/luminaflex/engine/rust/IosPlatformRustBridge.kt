package com.luminaflex.engine.rust

import com.luminaflex.engine.platform.RdpConnectOptions
import com.luminaflex.engine.platform.RustDiscoveredHost
import com.luminaflex.engine.platform.RustRdpDisplay
import com.luminaflex.engine.platform.RustSshExecResult
import com.luminaflex.engine.platform.RustVncDisplay
import com.luminaflex.engine.platform.VncConnectOptions
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaFileTransferDelegateProtocol
import lumina_ffi.LuminaVncClipboardDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.darwin.NSObject
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
internal object IosPlatformRustBridge {
    private val bridge = LuminaFfiBridge.shared()

    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> =
        IosFfiInterop.runResult("mdnsDiscoverHosts") { errorPtr ->
            bridge.mdnsDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.map(::toDiscoveredHost)
        }

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> =
        IosFfiInterop.runResult("vncDiscoverHosts") { errorPtr ->
            bridge.vncDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.map(::toDiscoveredHost)
        } ?: emptyList()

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
            bridge.vncConnectWithConfig(
                endpoint = options.endpoint,
                password = options.password,
                username = options.username,
                authMode = options.authMode,
                sshHost = options.sshTunnel?.host,
                sshPort = options.sshTunnel?.port?.toUShort(),
                sshUsername = options.sshTunnel?.username,
                sshPassword = options.sshTunnel?.password,
                sshPrivateKeyPath = options.sshTunnel?.privateKeyPath,
                sshRemoteHost = options.sshTunnel?.remoteHost,
                sshRemotePort = options.sshTunnel?.remotePort?.toUShort(),
                useTls = options.useTls,
                errorPtr,
            )
        }
    }

    fun vncDisconnect() {
        bridge.vncDisconnect()
    }

    fun vncWidth(): Int =
        IosFfiInterop.runResult("vncWidth") { errorPtr ->
            bridge.vncWidthAndReturnError(errorPtr)?.intValue
        }

    fun vncHeight(): Int =
        IosFfiInterop.runResult("vncHeight") { errorPtr ->
            bridge.vncHeightAndReturnError(errorPtr)?.intValue
        }

    fun vncDesktopName(): String =
        IosFfiInterop.runResult("vncDesktopName") { errorPtr ->
            bridge.vncDesktopNameAndReturnError(errorPtr)
        }

    fun vncListDisplays(): List<RustVncDisplay> =
        IosFfiInterop.runResult("vncListDisplays") { errorPtr ->
            bridge.vncListDisplaysAndReturnError(errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.mapIndexed { index, dict ->
                    RustVncDisplay(
                        index = (dict["index"] as? platform.Foundation.NSNumber)?.intValue ?: index,
                        width = (dict["width"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        height = (dict["height"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        name = dict["name"] as? String ?: "Display",
                        primary = (dict["primary"] as? platform.Foundation.NSNumber)?.boolValue ?: false,
                    )
                }
        } ?: emptyList()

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

    fun vncPoll(
        onClipboard: (String) -> Unit,
        onClipboardImage: (ByteArray) -> Unit = {},
    ): VideoFrame? =
        IosFfiInterop.runResult("vncPoll") { errorPtr ->
            bridge.vncPollWithClipboardDelegateWithClipboardDelegate(
                clipboardDelegate = object : NSObject(), LuminaVncClipboardDelegateProtocol {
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
            )?.let { toVideoFrame(it as NSDictionary) }
        }

    fun vncCursorRgba(): com.luminaflex.engine.platform.RustVncCursor? =
        IosFfiInterop.runOptional("vncCursorRgba") { errorPtr ->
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

    fun vncFileChannelOpen(hostAddr: String, certPath: String) {
        IosFfiInterop.runBool("vncFileChannelOpen") { errorPtr ->
            bridge.vncFileChannelOpenWithHostAddr(hostAddr, certPath, errorPtr)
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
                override fun onProgressWithTransferId(
                    transferId: String,
                    bytesTransferred: ULong,
                    totalBytes: ULong,
                ) {
                    onProgress(transferId, bytesTransferred.toLong(), totalBytes.toLong())
                }
            },
        )
    }

    fun vncFileChannelStartTransfer(path: String, direction: String): String =
        IosFfiInterop.runResult("vncFileChannelStartTransfer") { errorPtr ->
            bridge.vncFileChannelStartTransferWithPath(path, direction, errorPtr)
        }

    fun vncFileChannelRequestDownload(remotePath: String): String =
        IosFfiInterop.runResult("vncFileChannelRequestDownload") { errorPtr ->
            bridge.vncFileChannelRequestDownloadWithPath(remotePath, errorPtr)
        }

    fun vncSftpOpen(config: com.luminaflex.engine.platform.VncSshConfig) {
        IosFfiInterop.runBool("vncSftpOpen") { errorPtr ->
            bridge.vncSftpOpenWithConfig(
                host = config.host,
                port = config.port.toUShort(),
                username = config.username,
                password = config.password,
                privateKeyPath = config.privateKeyPath,
                remoteHost = config.remoteHost,
                remotePort = config.remotePort.toUShort().takeIf { config.remotePort > 0 },
                errorPtr,
            )
        }
    }

    fun vncSftpClose() {
        bridge.vncSftpClose()
    }

    fun vncSftpIsOpen(): Boolean = bridge.vncSftpIsOpen()

    fun vncSftpList(path: String): com.luminaflex.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("vncSftpList") { errorPtr ->
            bridge.vncSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
        } ?: com.luminaflex.engine.platform.RustSftpListing(path, null, emptyList())

    fun vncSftpDownload(remotePath: String, localPath: String): Long =
        IosFfiInterop.runResult("vncSftpDownload") { errorPtr ->
            bridge.vncSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        } ?: 0L

    fun vncSftpUpload(localPath: String, remotePath: String): Long =
        IosFfiInterop.runResult("vncSftpUpload") { errorPtr ->
            bridge.vncSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        } ?: 0L

    fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long =
        IosFfiInterop.runResult("vncSftpUploadBytes") { errorPtr ->
            bridge.vncSftpUploadBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
        } ?: 0L

    fun vncSftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? =
        IosFfiInterop.runOptional("vncSftpReadBytes") { errorPtr ->
            bridge.vncSftpReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
        }

    fun vncSshExec(command: String): RustSshExecResult =
        IosFfiInterop.runResult("vncSshExec") { errorPtr ->
            bridge.vncSshExecWithCommand(command, errorPtr)?.let { dict ->
                RustSshExecResult(
                    exitCode = (dict.objectForKey("exitCode") as? platform.Foundation.NSNumber)?.intValue ?: -1,
                    output = dict.objectForKey("output") as? String ?: "",
                )
            }
        } ?: RustSshExecResult(exitCode = -1, output = "")

    fun rdpConnectConfig(options: RdpConnectOptions) {
        IosFfiInterop.runBool("rdpConnectConfig") { errorPtr ->
            bridge.rdpConnectWithConfig(
                host = options.host,
                port = options.port.toUShort(),
                username = options.username,
                password = options.password,
                domain = options.domain,
                width = options.width.toUShort(),
                height = options.height.toUShort(),
                errorPtr,
            )
        }
    }

    fun rdpDisconnect() {
        bridge.rdpDisconnect()
    }

    fun rdpWidth(): Int =
        IosFfiInterop.runResult("rdpWidth") { errorPtr ->
            bridge.rdpWidthAndReturnError(errorPtr)?.intValue
        }

    fun rdpHeight(): Int =
        IosFfiInterop.runResult("rdpHeight") { errorPtr ->
            bridge.rdpHeightAndReturnError(errorPtr)?.intValue
        }

    fun rdpDesktopName(): String =
        IosFfiInterop.runResult("rdpDesktopName") { errorPtr ->
            bridge.rdpDesktopNameAndReturnError(errorPtr)
        }

    fun rdpRequestFrame() {
        IosFfiInterop.runBool("rdpRequestFrame") { errorPtr ->
            bridge.rdpRequestFrameAndReturnError(errorPtr)
        }
    }

    fun rdpPoll(): VideoFrame? =
        IosFfiInterop.runOptional("rdpPoll") { errorPtr ->
            bridge.rdpPollAndReturnError(errorPtr)?.let { toVideoFrame(it as NSDictionary) }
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

    fun rdpListDisplays(): List<RustRdpDisplay> =
        IosFfiInterop.runResult("rdpListDisplays") { errorPtr ->
            bridge.rdpListDisplaysAndReturnError(errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.mapIndexed { index, dict ->
                    RustRdpDisplay(
                        index = (dict["index"] as? platform.Foundation.NSNumber)?.intValue ?: index,
                        width = (dict["width"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        height = (dict["height"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        name = dict["name"] as? String ?: "Display",
                        primary = (dict["primary"] as? platform.Foundation.NSNumber)?.boolValue ?: false,
                    )
                }
        } ?: emptyList()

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

    fun rdpPollClipboardText(): String? =
        IosFfiInterop.runOptional("rdpPollClipboardText") { errorPtr ->
            bridge.rdpPollClipboardTextAndReturnError(errorPtr)
        }

    fun rdpPollClipboardImage(): ByteArray? =
        IosFfiInterop.runOptional("rdpPollClipboardImage") { errorPtr ->
            bridge.rdpPollClipboardImageAndReturnError(errorPtr)?.toByteArray()
        }

    fun rdpPollAudioPcm(): List<ByteArray> =
        IosFfiInterop.runResult("rdpPollAudioPcm") { errorPtr ->
            bridge.rdpPollAudioPcmAndReturnError(errorPtr)
                ?.filterIsInstance<NSData>()
                ?.map { it.toByteArray() }
        } ?: emptyList()

    fun rdpShareListDirectory(path: String): com.luminaflex.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("rdpShareListDirectory") { errorPtr ->
            bridge.rdpShareListDirectoryWithPath(path, errorPtr)?.let(::toSftpListing)
        } ?: com.luminaflex.engine.platform.RustSftpListing(path, null, emptyList())

    fun rdpShareReadBytes(remotePath: String, maxBytes: Long): ByteArray =
        IosFfiInterop.runResult("rdpShareReadBytes") { errorPtr ->
            bridge.rdpShareReadBytesWithRemotePath(remotePath, maxBytes, errorPtr)?.toByteArray()
        } ?: ByteArray(0)

    fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long =
        IosFfiInterop.runResult("rdpShareWriteBytes") { errorPtr ->
            bridge.rdpShareWriteBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
        } ?: 0L

    fun rdpShareUploadLocal(localPath: String, remotePath: String): Long =
        IosFfiInterop.runResult("rdpShareUploadLocal") { errorPtr ->
            bridge.rdpShareUploadLocalWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        } ?: 0L

    fun rdpShareDownload(remotePath: String, localPath: String): Long =
        IosFfiInterop.runResult("rdpShareDownload") { errorPtr ->
            bridge.rdpShareDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        } ?: 0L

    fun rdpSftpOpen(config: com.luminaflex.engine.platform.VncSshConfig) {
        IosFfiInterop.runBool("rdpSftpOpen") { errorPtr ->
            bridge.rdpSftpOpenWithConfig(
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

    fun rdpSftpList(path: String): com.luminaflex.engine.platform.RustSftpListing =
        IosFfiInterop.runResult("rdpSftpList") { errorPtr ->
            bridge.rdpSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
        } ?: com.luminaflex.engine.platform.RustSftpListing(path, null, emptyList())

    fun rdpSftpDownload(remotePath: String, localPath: String): Long =
        IosFfiInterop.runResult("rdpSftpDownload") { errorPtr ->
            bridge.rdpSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        } ?: 0L

    fun rdpSftpUpload(localPath: String, remotePath: String): Long =
        IosFfiInterop.runResult("rdpSftpUpload") { errorPtr ->
            bridge.rdpSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        } ?: 0L

    private fun toSftpListing(dict: NSDictionary): com.luminaflex.engine.platform.RustSftpListing {
        val entries = (dict.objectForKey("entries") as? List<*>)?.mapNotNull { item ->
            val entry = item as? NSDictionary ?: return@mapNotNull null
            com.luminaflex.engine.platform.RustSftpEntry(
                name = entry.objectForKey("name") as? String ?: "",
                path = entry.objectForKey("path") as? String ?: "",
                isDirectory = (entry.objectForKey("isDirectory") as? platform.Foundation.NSNumber)?.boolValue ?: false,
                sizeBytes = (entry.objectForKey("sizeBytes") as? Number)?.toLong() ?: 0L,
            )
        } ?: emptyList()
        return com.luminaflex.engine.platform.RustSftpListing(
            currentPath = dict.objectForKey("currentPath") as? String ?: "",
            parentPath = dict.objectForKey("parentPath") as? String,
            entries = entries,
        )
    }

    private fun toVncCursor(dict: NSDictionary): com.luminaflex.engine.platform.RustVncCursor {
        val data = dict.objectForKey("rgba") as NSData
        return com.luminaflex.engine.platform.RustVncCursor(
            width = (dict.objectForKey("width") as? Number)?.toInt() ?: 0,
            height = (dict.objectForKey("height") as? Number)?.toInt() ?: 0,
            hotspotX = (dict.objectForKey("hotspotX") as? Number)?.toInt() ?: 0,
            hotspotY = (dict.objectForKey("hotspotY") as? Number)?.toInt() ?: 0,
            rgba = data.toByteArray(),
        )
    }

    private fun toDiscoveredHost(dict: NSDictionary): RustDiscoveredHost =
        RustDiscoveredHost(
            id = dict.objectForKey("id") as? String ?: "",
            name = dict.objectForKey("name") as? String ?: "",
            address = dict.objectForKey("address") as? String ?: "",
            port = (dict.objectForKey("port") as? Number)?.toInt() ?: 0,
            platform = dict.objectForKey("platform") as? String ?: "ios",
        )

    private fun toVideoFrame(dict: NSDictionary): VideoFrame {
        val data = dict.objectForKey("data") as NSData
        return VideoFrame(
            width = (dict.objectForKey("width") as? Number)?.toInt() ?: 0,
            height = (dict.objectForKey("height") as? Number)?.toInt() ?: 0,
            timestampUs = (dict.objectForKey("timestampUs") as? Number)?.toLong() ?: 0L,
            data = data.toByteArray(),
            stride = (dict.objectForKey("stride") as? Number)?.toInt() ?: 0,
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

    private fun ByteArray.toNSData(): NSData =
        if (isEmpty()) {
            NSData.create(bytes = null, length = 0u)
        } else {
            usePinned { pinned ->
                NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
            }
        }
}