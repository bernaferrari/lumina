package com.lumina.engine.platform

import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.VideoFrame

data class RustDiscoveredHost(val id: String, val name: String, val address: String, val port: Int, val platform: String)

/** UniFFI-backed platform services shared by Android, iOS, and desktop. */
expect object PlatformRust {
    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost>

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost>

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String)

    fun mdnsStopAdvertising()

    fun vncConnect(endpoint: String, password: String?)

    fun vncConnectConfig(options: VncConnectOptions)

    internal fun openVncSession(options: VncConnectOptions): OwnedVncSession

    fun vncSessionToken(): ULong
    fun vncDisconnectForSession(generation: ULong)
    fun vncDisconnect()

    fun vncWidth(): Int

    fun vncHeight(): Int

    fun vncDesktopName(): String

    fun vncListDisplays(): List<RustVncDisplay>

    fun vncSelectDisplay(index: Int)

    fun vncRequestFrame()

    fun vncPoll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit = {}): VideoFrame?

    fun vncCursorRgba(): com.lumina.engine.platform.RustVncCursor?

    fun vncSendPointer(x: Int, y: Int, buttonMask: Int)

    fun vncSendKey(keySym: Int, pressed: Boolean)

    fun vncSendClipboard(text: String)

    fun vncSendClipboardImage(data: ByteArray, mimeType: String? = null)

    fun vncSftpOpen(config: VncSshConfig)

    fun vncSftpClose()

    fun vncSftpIsOpen(): Boolean

    fun vncSftpList(path: String): RustSftpListing

    fun vncSftpDownload(remotePath: String, localPath: String): Long

    fun vncSftpUpload(localPath: String, remotePath: String): Long

    fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long

    fun vncSftpReadBytes(remotePath: String, maxBytes: Long = 10L * 1024L * 1024L): ByteArray?

    fun vncSshExec(command: String): RustSshExecResult

    suspend fun rdpConnectConfig(options: RdpConnectOptions): ULong

    fun rdpSessionToken(): ULong
    fun rdpDisconnectForSession(generation: ULong)

    fun rdpWidth(): Int

    fun rdpHeight(): Int

    fun rdpDesktopName(): String

    fun rdpRequestFrame()

    fun rdpPoll(): VideoFrame?

    fun rdpSendPointer(x: Int, y: Int, buttonMask: Int)

    fun rdpSendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int)

    fun rdpSendKey(keyCode: Int, pressed: Boolean)

    fun rdpSendText(text: String)

    fun rdpListDisplays(): List<RustRdpDisplay>

    fun rdpSelectDisplay(index: Int)

    fun rdpSendClipboardText(text: String)

    fun rdpSendClipboardImage(data: ByteArray, mimeType: String?)

    fun rdpRequestRemoteClipboard()

    fun rdpPollClipboardText(): String?

    fun rdpPollClipboardImage(): ByteArray?

    fun rdpPollAudioPcm(): List<ByteArray>

    fun rdpShareListDirectory(path: String): RustSftpListing

    fun rdpShareReadBytes(remotePath: String, maxBytes: Long = 10L * 1024L * 1024L): ByteArray

    fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long

    fun rdpShareUploadLocal(localPath: String, remotePath: String): Long

    fun rdpShareDownload(remotePath: String, localPath: String): Long

    internal fun rdpReceiveFile(generation: ULong, path: String, fileName: String, localPath: String): NativeDownloadReceipt

    fun rdpSftpOpenOwned(generation: ULong, config: VncSshConfig)

    fun rdpSftpClose()

    fun rdpSftpIsOpenOwned(generation: ULong): Boolean

    fun rdpSftpListOwned(generation: ULong, path: String): RustSftpListing

    fun rdpSftpDownloadOwned(generation: ULong, remotePath: String, localPath: String): Long

    fun rdpSftpUploadOwned(generation: ULong, localPath: String, remotePath: String): Long
}
