@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.rust

import com.lumina.engine.platform.OwnedRdpSession
import com.lumina.engine.platform.OwnedVncFrame
import com.lumina.engine.platform.OwnedVncSession
import com.lumina.engine.platform.RdpConnectOptions
import com.lumina.engine.platform.RdpDesktop
import com.lumina.engine.platform.RustDiscoveredHost
import com.lumina.engine.platform.RustRdpDisplay
import com.lumina.engine.platform.RustSftpListing
import com.lumina.engine.platform.RustSshExecResult
import com.lumina.engine.platform.RustVncCursor
import com.lumina.engine.platform.RustVncDisplay
import com.lumina.engine.platform.VncConnectOptions
import com.lumina.engine.platform.VncDesktop
import com.lumina.engine.platform.VncSshConfig
import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaVncClipboardDelegateProtocol
import lumina_ffi.mdnsAdvertiseWithHostId
import lumina_ffi.mdnsDiscoverHostsWithTimeoutMs
import lumina_ffi.mdnsStopAdvertisingAndReturnError
import lumina_ffi.rdpDesktopNameAndReturnError
import lumina_ffi.rdpDisconnect
import lumina_ffi.rdpHeightAndReturnError
import lumina_ffi.rdpListDisplaysAndReturnError
import lumina_ffi.rdpPollAndReturnError
import lumina_ffi.rdpPollClipboardImageAndReturnError
import lumina_ffi.rdpPollClipboardTextAndReturnError
import lumina_ffi.rdpReceiveFileWithPath
import lumina_ffi.rdpRequestFrameAndReturnError
import lumina_ffi.rdpRequestRemoteClipboardAndReturnError
import lumina_ffi.rdpSendClipboardImageWithData
import lumina_ffi.rdpSendClipboardTextWithText
import lumina_ffi.rdpSendKeyWithKeyCode
import lumina_ffi.rdpSendPointerWithX
import lumina_ffi.rdpSendTextWithText
import lumina_ffi.rdpSendWheelWithX
import lumina_ffi.rdpSftpClose
import lumina_ffi.rdpSftpDownloadWithRemotePath
import lumina_ffi.rdpSftpIsOpen
import lumina_ffi.rdpSftpListWithPath
import lumina_ffi.rdpSftpOpenWithConfigWithHost
import lumina_ffi.rdpSftpUploadWithLocalPath
import lumina_ffi.rdpShareDownloadWithRemotePath
import lumina_ffi.rdpShareListDirectoryWithPath
import lumina_ffi.rdpShareReadBytesWithRemotePath
import lumina_ffi.rdpShareUploadLocalWithLocalPath
import lumina_ffi.rdpShareWriteBytesWithData
import lumina_ffi.rdpWidthAndReturnError
import lumina_ffi.vncConnectWithConfigWithEndpoint
import lumina_ffi.vncCursorRgbaAndReturnError
import lumina_ffi.vncDesktopNameAndReturnError
import lumina_ffi.vncDisconnect
import lumina_ffi.vncDiscoverHostsWithTimeoutMs
import lumina_ffi.vncHeightAndReturnError
import lumina_ffi.vncListDisplaysAndReturnError
import lumina_ffi.vncPollWithClipboardDelegateWithClipboardDelegate
import lumina_ffi.vncReceiveFileWithRemotePath
import lumina_ffi.vncSelectDisplayWithIndex
import lumina_ffi.vncSendClipboardImageWithData
import lumina_ffi.vncSendClipboardWithText
import lumina_ffi.vncSendKeyWithKeySym
import lumina_ffi.vncSendPointerWithX
import lumina_ffi.vncSftpIsOpen
import lumina_ffi.vncSftpListWithPath
import lumina_ffi.vncSftpOpenWithConfigWithHost
import lumina_ffi.vncSftpReadBytesWithRemotePath
import lumina_ffi.vncSftpUploadBytesWithData
import lumina_ffi.vncSftpUploadWithLocalPath
import lumina_ffi.vncSshExecWithCommand
import lumina_ffi.vncWidthAndReturnError
import platform.Foundation.NSData
import platform.Foundation.create
import platform.darwin.NSObject
import platform.posix.memcpy

internal object IosPlatformRustBridge {
    private val bridge = LuminaFfiBridge.shared()

    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosFfiInterop.runResult("mdnsDiscoverHosts") { errorPtr ->
        bridge.mdnsDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)?.filterIsInstance<Map<*, *>>()?.map(::toDiscoveredHost)
    }

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosFfiInterop.runResult("vncDiscoverHosts") { errorPtr ->
        bridge.vncDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)?.filterIsInstance<Map<*, *>>()?.map(::toDiscoveredHost)
    }

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosFfiInterop.runBool("mdnsAdvertise") { errorPtr ->
            bridge.mdnsAdvertiseWithHostId(hostId, name, port.toUShort(), platform, errorPtr)
        }
    }

    fun mdnsStopAdvertising() {
        IosFfiInterop.runBool("mdnsStopAdvertising") { errorPtr -> bridge.mdnsStopAdvertisingAndReturnError(errorPtr) }
    }

    internal fun openVncSession(options: VncConnectOptions): OwnedVncSession {
        val session = LuminaFfiBridge.newViewerBridge()
        IosFfiInterop.runBool("vncConnectConfig") { errorPtr ->
            session.vncConnectWithConfigWithEndpoint(
                options.endpoint, options.password, options.username, options.authMode,
                options.sshTunnel?.host, options.sshTunnel?.port?.toUInt() ?: 0u, options.sshTunnel?.username,
                options.sshTunnel?.password, options.sshTunnel?.privateKeyPath,
                options.sshTunnel?.hostKeyFingerprint, options.sshTunnel?.remoteHost,
                options.sshTunnel?.remotePort?.toUInt() ?: 0u, options.useTls, options.pinnedFingerprint, errorPtr,
            )
        }
        return object : OwnedVncSession {
            override fun close() = session.vncDisconnect()
            override fun desktop() = VncDesktop(vncWidth(session), vncHeight(session), vncDesktopName(session), vncListDisplays(session))
            override fun selectDisplay(index: Int) = vncSelectDisplay(index, session)
            override fun poll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): OwnedVncFrame? =
                readVncFrame(onClipboard, onClipboardImage, session)?.let { values ->
                    OwnedVncFrame(
                        toVideoFrame(values),
                        (values["viewportRevision"] as? Number)?.toLong()?.toULong() ?: error("The VNC frame has no viewport revision"),
                    )
                }
            override fun cursorChange() = vncCursorRgba(session)
            override fun sendPointer(x: Int, y: Int, buttonMask: Int, viewportRevision: ULong) =
                vncSendPointer(x, y, buttonMask, session, viewportRevision)
            override fun sendKey(keySym: Int, pressed: Boolean, viewportRevision: ULong) =
                vncSendKey(keySym, pressed, session, viewportRevision)
            override fun sendClipboard(text: String) = vncSendClipboard(text, session)
            override fun sendClipboardImage(data: ByteArray, mimeType: String?) = vncSendClipboardImage(data, mimeType, session)
            override fun sftpOpen(config: VncSshConfig) = vncSftpOpen(config, session)
            override fun sftpIsOpen() = session.vncSftpIsOpen()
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

    internal suspend fun openRdpSession(options: RdpConnectOptions): OwnedRdpSession {
        val session = LuminaFfiBridge.newViewerBridge()
        val attempt = lumina_ffi.LuminaRdpAttempt()
        return runCancellableRdpConnect(attempt::cancel) {
            IosFfiInterop.runBool("rdpConnect") { errorPtr ->
                attempt.connectWithHost(
                    options.host, options.port.toUShort(), options.username,
                    options.password, options.domain, options.width.toUShort(), options.height.toUShort(),
                    options.pinnedFingerprint, session, errorPtr,
                )
            }
            rdpSession(session)
        }
    }

    private fun rdpSession(session: LuminaFfiBridge): OwnedRdpSession = object : OwnedRdpSession {
        override fun close() = session.rdpDisconnect()
        override fun desktop() = RdpDesktop(rdpWidth(session), rdpHeight(session), rdpDesktopName(session), rdpListDisplays(session))
        override fun requestFrame() = rdpRequestFrame(session)
        override fun poll(): VideoFrame? = IosFfiInterop.runOptional("rdpPoll") { errorPtr ->
            session.rdpPollAndReturnError(errorPtr)?.let(::toVideoFrame)
        }
        override fun sendPointer(x: Int, y: Int, buttonMask: Int) {
            IosFfiInterop.runBool("rdpSendPointer") { errorPtr ->
                session.rdpSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), errorPtr)
            }
        }
        override fun sendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) {
            IosFfiInterop.runBool("rdpSendWheel") { errorPtr ->
                session.rdpSendWheelWithX(x.toUShort(), y.toUShort(), deltaX, deltaY, errorPtr)
            }
        }
        override fun sendKey(keyCode: Int, pressed: Boolean) {
            IosFfiInterop.runBool("rdpSendKey") { errorPtr -> session.rdpSendKeyWithKeyCode(keyCode.toUInt(), pressed, errorPtr) }
        }
        override fun sendText(text: String) {
            IosFfiInterop.runBool("rdpSendText") { errorPtr -> session.rdpSendTextWithText(text, errorPtr) }
        }
        override fun sendClipboardText(text: String) {
            IosFfiInterop.runBool("rdpSendClipboardText") { errorPtr -> session.rdpSendClipboardTextWithText(text, errorPtr) }
        }
        override fun sendClipboardImage(data: ByteArray, mimeType: String?) {
            IosFfiInterop.runBool("rdpSendClipboardImage") { errorPtr ->
                session.rdpSendClipboardImageWithData(data.toNSData(), mimeType, errorPtr)
            }
        }
        override fun requestRemoteClipboard() {
            IosFfiInterop.runBool("rdpRequestRemoteClipboard") { errorPtr -> session.rdpRequestRemoteClipboardAndReturnError(errorPtr) }
        }
        override fun pollClipboardText(): String? = IosFfiInterop.runOptional("rdpPollClipboardText") { errorPtr ->
            session.rdpPollClipboardTextAndReturnError(errorPtr)
        }
        override fun pollClipboardImage(): ByteArray? = IosFfiInterop.runOptional("rdpPollClipboardImage") { errorPtr ->
            session.rdpPollClipboardImageAndReturnError(errorPtr)?.toByteArray()
        }
        override fun shareListDirectory(path: String): RustSftpListing = IosFfiInterop.runResult("rdpShareListDirectory") { errorPtr ->
            session.rdpShareListDirectoryWithPath(path, errorPtr)?.let(::toSftpListing)
        }
        override fun shareReadBytes(remotePath: String, maxBytes: Long): ByteArray =
            IosFfiInterop.runResult("rdpShareReadBytes") { errorPtr ->
                session.rdpShareReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
            }
        override fun shareWriteBytes(data: ByteArray, remotePath: String): Long =
            IosFfiInterop.runResult("rdpShareWriteBytes") { errorPtr ->
                session.rdpShareWriteBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
            }
        override fun shareUploadLocal(localPath: String, remotePath: String): Long =
            IosFfiInterop.runResult("rdpShareUploadLocal") { errorPtr ->
                session.rdpShareUploadLocalWithLocalPath(localPath, remotePath, errorPtr)?.longValue
            }
        override fun shareDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("rdpShareDownload") { errorPtr ->
            session.rdpShareDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        }
        override fun receiveFile(path: String, fileName: String, localPath: String): NativeDownloadReceipt =
            IosFfiInterop.runResult("rdpReceiveFile") { errorPtr ->
                session.rdpReceiveFileWithPath(path, fileName, localPath, errorPtr)?.let(::toDownloadReceipt)
            }
        override fun sftpOpen(config: VncSshConfig) {
            IosFfiInterop.runBool("rdpSftpOpen") { errorPtr ->
                session.rdpSftpOpenWithConfigWithHost(
                    config.host, config.port.toUInt(), config.username, config.password, config.privateKeyPath,
                    config.hostKeyFingerprint, config.remoteHost, config.remotePort.toUInt(), errorPtr,
                )
            }
        }
        override fun sftpClose() = session.rdpSftpClose()
        override fun sftpIsOpen(): Boolean = session.rdpSftpIsOpen()
        override fun sftpList(path: String): RustSftpListing = IosFfiInterop.runResult("rdpSftpList") { errorPtr ->
            session.rdpSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
        }
        override fun sftpDownload(remotePath: String, localPath: String): Long = IosFfiInterop.runResult("rdpSftpDownload") { errorPtr ->
            session.rdpSftpDownloadWithRemotePath(remotePath, localPath, errorPtr)?.longValue
        }
        override fun sftpUpload(localPath: String, remotePath: String): Long = IosFfiInterop.runResult("rdpSftpUpload") { errorPtr ->
            session.rdpSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        }
    }

    private fun vncWidth(session: LuminaFfiBridge): Int = IosFfiInterop.runResult("vncWidth") { errorPtr ->
        session.vncWidthAndReturnError(errorPtr)?.intValue
    }

    private fun vncHeight(session: LuminaFfiBridge): Int = IosFfiInterop.runResult("vncHeight") { errorPtr ->
        session.vncHeightAndReturnError(errorPtr)?.intValue
    }

    private fun vncDesktopName(session: LuminaFfiBridge): String = IosFfiInterop.runResult("vncDesktopName") { errorPtr ->
        session.vncDesktopNameAndReturnError(errorPtr)
    }

    private fun vncListDisplays(session: LuminaFfiBridge): List<RustVncDisplay> = IosFfiInterop.runResult("vncListDisplays") { errorPtr ->
        session.vncListDisplaysAndReturnError(errorPtr)?.filterIsInstance<Map<*, *>>()?.mapIndexed { index, dict ->
            RustVncDisplay(
                index = (dict["index"] as? Number)?.toInt() ?: index,
                width = (dict["width"] as? Number)?.toInt() ?: 0,
                height = (dict["height"] as? Number)?.toInt() ?: 0,
                name = dict["name"] as? String ?: "Display",
                primary = dict["primary"] as? Boolean ?: false,
            )
        }
    }

    private fun vncSelectDisplay(index: Int, session: LuminaFfiBridge) {
        IosFfiInterop.runBool("vncSelectDisplay") { errorPtr -> session.vncSelectDisplayWithIndex(index.toUInt(), errorPtr) }
    }

    private fun readVncFrame(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit, session: LuminaFfiBridge): Map<*, *>? =
        IosFfiInterop.runOptional("vncPoll") { errorPtr ->
            session.vncPollWithClipboardDelegateWithClipboardDelegate(
                clipboardDelegate = object : NSObject(), LuminaVncClipboardDelegateProtocol {
                    override fun onClipboardWithText(text: String) = onClipboard(text)
                    override fun onClipboardImageWithMimeType(mimeType: String, data: NSData) {
                        if (data.length > 0u) onClipboardImage(data.toByteArray())
                    }
                },
                errorPtr,
            )
        }

    private fun vncCursorRgba(session: LuminaFfiBridge): RustVncCursor? = IosFfiInterop.runOptional("vncCursorRgba") { errorPtr ->
        session.vncCursorRgbaAndReturnError(errorPtr)?.let(::toVncCursor)
    }

    private fun vncSendPointer(x: Int, y: Int, buttonMask: Int, session: LuminaFfiBridge, viewportRevision: ULong) {
        IosFfiInterop.runBool("vncSendPointer") { errorPtr ->
            session.vncSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), viewportRevision, errorPtr)
        }
    }

    private fun vncSendKey(keySym: Int, pressed: Boolean, session: LuminaFfiBridge, viewportRevision: ULong) {
        IosFfiInterop.runBool("vncSendKey") { errorPtr ->
            session.vncSendKeyWithKeySym(keySym.toUInt(), pressed, viewportRevision, errorPtr)
        }
    }

    private fun vncSendClipboard(text: String, session: LuminaFfiBridge) {
        IosFfiInterop.runBool("vncSendClipboard") { errorPtr -> session.vncSendClipboardWithText(text, errorPtr) }
    }

    private fun vncSendClipboardImage(data: ByteArray, mimeType: String?, session: LuminaFfiBridge) {
        IosFfiInterop.runBool("vncSendClipboardImage") { errorPtr ->
            session.vncSendClipboardImageWithData(data.toNSData(), mimeType, errorPtr)
        }
    }

    private fun vncSftpOpen(config: VncSshConfig, session: LuminaFfiBridge) {
        IosFfiInterop.runBool("vncSftpOpen") { errorPtr ->
            session.vncSftpOpenWithConfigWithHost(
                config.host, config.port.toUShort(), config.username, config.password, config.privateKeyPath,
                config.hostKeyFingerprint, config.remoteHost, config.remotePort.toUInt().takeIf { config.remotePort > 0 } ?: 0u, errorPtr,
            )
        }
    }

    private fun vncSftpList(path: String, session: LuminaFfiBridge): RustSftpListing = IosFfiInterop.runResult("vncSftpList") { errorPtr ->
        session.vncSftpListWithPath(path, errorPtr)?.let(::toSftpListing)
    }

    private fun vncSftpUpload(localPath: String, remotePath: String, session: LuminaFfiBridge): Long =
        IosFfiInterop.runResult("vncSftpUpload") { errorPtr ->
            session.vncSftpUploadWithLocalPath(localPath, remotePath, errorPtr)?.longValue
        }

    private fun vncSftpUploadBytes(data: ByteArray, remotePath: String, session: LuminaFfiBridge): Long =
        IosFfiInterop.runResult("vncSftpUploadBytes") { errorPtr ->
            session.vncSftpUploadBytesWithData(data.toNSData(), remotePath, errorPtr)?.longValue
        }

    private fun vncSftpReadBytes(remotePath: String, maxBytes: Long, session: LuminaFfiBridge): ByteArray? =
        IosFfiInterop.runOptional("vncSftpReadBytes") { errorPtr ->
            session.vncSftpReadBytesWithRemotePath(remotePath, maxBytes.toULong(), errorPtr)?.toByteArray()
        }

    private fun vncSshExec(command: String, session: LuminaFfiBridge): RustSshExecResult =
        IosFfiInterop.runResult("vncSshExec") { errorPtr ->
            session.vncSshExecWithCommand(command, errorPtr)?.let { dict ->
                RustSshExecResult((dict["exitCode"] as? Number)?.toInt() ?: -1, dict["output"] as? String ?: "")
            }
        }

    private fun rdpWidth(session: LuminaFfiBridge): Int = IosFfiInterop.runResult("rdpWidth") { errorPtr ->
        session.rdpWidthAndReturnError(errorPtr)?.intValue
    }

    private fun rdpHeight(session: LuminaFfiBridge): Int = IosFfiInterop.runResult("rdpHeight") { errorPtr ->
        session.rdpHeightAndReturnError(errorPtr)?.intValue
    }

    private fun rdpDesktopName(session: LuminaFfiBridge): String = IosFfiInterop.runResult("rdpDesktopName") { errorPtr ->
        session.rdpDesktopNameAndReturnError(errorPtr)
    }

    private fun rdpRequestFrame(session: LuminaFfiBridge) {
        IosFfiInterop.runBool("rdpRequestFrame") { errorPtr -> session.rdpRequestFrameAndReturnError(errorPtr) }
    }

    private fun rdpListDisplays(session: LuminaFfiBridge): List<RustRdpDisplay> = IosFfiInterop.runResult("rdpListDisplays") { errorPtr ->
        session.rdpListDisplaysAndReturnError(errorPtr)?.filterIsInstance<Map<*, *>>()?.mapIndexed { index, dict ->
            RustRdpDisplay(
                index = (dict["index"] as? Number)?.toInt() ?: index,
                width = (dict["width"] as? Number)?.toInt() ?: 0,
                height = (dict["height"] as? Number)?.toInt() ?: 0,
                name = dict["name"] as? String ?: "Display",
                primary = dict["primary"] as? Boolean ?: false,
            )
        }
    }

    private fun toDownloadReceipt(dict: Map<*, *>): NativeDownloadReceipt? {
        val bytes = (dict["bytes"] as? Number)?.toLong() ?: return null
        return NativeDownloadReceipt(bytes, dict["completionToken"] as? String)
    }

    private fun toSftpListing(dict: Map<*, *>): RustSftpListing {
        val entries = (dict["entries"] as? List<*>)?.mapNotNull { item ->
            val entry = item as? Map<*, *> ?: return@mapNotNull null
            com.lumina.engine.platform.RustSftpEntry(
                name = entry["name"] as? String ?: "",
                path = entry["path"] as? String ?: "",
                isDirectory = entry["isDirectory"] as? Boolean ?: false,
                sizeBytes = (entry["sizeBytes"] as? Number)?.toLong() ?: 0L,
            )
        } ?: emptyList()
        return RustSftpListing(dict["currentPath"] as? String ?: "", dict["parentPath"] as? String, entries)
    }

    private fun toVncCursor(dict: Map<*, *>): RustVncCursor {
        val data = dict["rgba"] as NSData
        return RustVncCursor(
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
        val length = length.toInt()
        if (length == 0) return ByteArray(0)
        return ByteArray(length).also { bytes ->
            bytes.usePinned { pinned -> memcpy(pinned.addressOf(0), this.bytes, length.toULong()) }
        }
    }

    private fun ByteArray.toNSData(): NSData = if (isEmpty()) {
        NSData.create(bytes = null, length = 0u)
    } else {
        usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
    }
}
