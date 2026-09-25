package com.lumina.engine.platform

import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.IosPlatformRustBridge

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosPlatformRustBridge.mdnsDiscoverHosts(timeoutMs)

    actual fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosPlatformRustBridge.vncDiscoverHosts(timeoutMs)

    actual fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosPlatformRustBridge.mdnsAdvertise(hostId, name, port, platform)
    }

    actual fun mdnsStopAdvertising() {
        IosPlatformRustBridge.mdnsStopAdvertising()
    }

    actual fun vncConnect(endpoint: String, password: String?) {
        IosPlatformRustBridge.vncConnect(endpoint, password)
    }

    actual fun vncConnectConfig(options: VncConnectOptions) {
        IosPlatformRustBridge.vncConnectConfig(options)
    }

    actual fun vncDisconnect() {
        IosPlatformRustBridge.vncDisconnect()
    }

    actual fun vncWidth(): Int = IosPlatformRustBridge.vncWidth()

    actual fun vncHeight(): Int = IosPlatformRustBridge.vncHeight()

    actual fun vncDesktopName(): String = IosPlatformRustBridge.vncDesktopName()

    actual fun vncListDisplays(): List<RustVncDisplay> = IosPlatformRustBridge.vncListDisplays()

    actual fun vncSelectDisplay(index: Int) {
        IosPlatformRustBridge.vncSelectDisplay(index)
    }

    actual fun vncRequestFrame() {
        IosPlatformRustBridge.vncRequestFrame()
    }

    actual fun vncPoll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): VideoFrame? =
        IosPlatformRustBridge.vncPoll(onClipboard, onClipboardImage)

    actual fun vncCursorRgba(): RustVncCursor? = IosPlatformRustBridge.vncCursorRgba()

    actual fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosPlatformRustBridge.vncSendPointer(x, y, buttonMask)
    }

    actual fun vncSendKey(keySym: Int, pressed: Boolean) {
        IosPlatformRustBridge.vncSendKey(keySym, pressed)
    }

    actual fun vncSendClipboard(text: String) {
        IosPlatformRustBridge.vncSendClipboard(text)
    }

    actual fun vncSendClipboardImage(data: ByteArray, mimeType: String?) {
        IosPlatformRustBridge.vncSendClipboardImage(data, mimeType)
    }

    actual fun vncFileChannelOpen(hostAddr: String, certPath: String, credential: String?) {
        IosPlatformRustBridge.vncFileChannelOpen(hostAddr, certPath, credential)
    }

    actual fun vncFileChannelClose() {
        IosPlatformRustBridge.vncFileChannelClose()
    }

    actual fun vncFileChannelIsOpen(): Boolean = IosPlatformRustBridge.vncFileChannelIsOpen()

    actual fun vncFileChannelSetIncomingDirectory(path: String) {
        IosPlatformRustBridge.vncFileChannelSetIncomingDirectory(path)
    }

    actual fun vncFileChannelStartProgressPump(onProgress: (String, Long, Long) -> Unit) {
        IosPlatformRustBridge.vncFileChannelStartProgressPump(onProgress)
    }

    actual fun vncStopFileProgressPump(sessionId: String) {
        IosPlatformRustBridge.vncStopFileProgressPump(sessionId)
    }

    actual fun vncFileChannelStartTransfer(path: String, direction: String): String =
        IosPlatformRustBridge.vncFileChannelStartTransfer(path, direction)

    actual fun vncFileChannelRequestDownload(remotePath: String): String = IosPlatformRustBridge.vncFileChannelRequestDownload(remotePath)

    actual fun vncSftpOpen(config: VncSshConfig) {
        IosPlatformRustBridge.vncSftpOpen(config)
    }

    actual fun vncSftpClose() {
        IosPlatformRustBridge.vncSftpClose()
    }

    actual fun vncSftpIsOpen(): Boolean = IosPlatformRustBridge.vncSftpIsOpen()

    actual fun vncSftpList(path: String): RustSftpListing = IosPlatformRustBridge.vncSftpList(path)

    actual fun vncSftpDownload(remotePath: String, localPath: String): Long = IosPlatformRustBridge.vncSftpDownload(remotePath, localPath)

    actual fun vncSftpUpload(localPath: String, remotePath: String): Long = IosPlatformRustBridge.vncSftpUpload(localPath, remotePath)

    actual fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long = IosPlatformRustBridge.vncSftpUploadBytes(data, remotePath)

    actual fun vncSftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? =
        IosPlatformRustBridge.vncSftpReadBytes(remotePath, maxBytes)

    actual fun vncSshExec(command: String): RustSshExecResult = IosPlatformRustBridge.vncSshExec(command)

    actual fun rdpConnectConfig(options: RdpConnectOptions) {
        IosPlatformRustBridge.rdpConnectConfig(options)
    }

    actual fun rdpDisconnect() {
        IosPlatformRustBridge.rdpDisconnect()
    }

    actual fun rdpWidth(): Int = IosPlatformRustBridge.rdpWidth()

    actual fun rdpHeight(): Int = IosPlatformRustBridge.rdpHeight()

    actual fun rdpDesktopName(): String = IosPlatformRustBridge.rdpDesktopName()

    actual fun rdpRequestFrame() {
        IosPlatformRustBridge.rdpRequestFrame()
    }

    actual fun rdpPoll(): VideoFrame? = IosPlatformRustBridge.rdpPoll()

    actual fun rdpSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosPlatformRustBridge.rdpSendPointer(x, y, buttonMask)
    }

    actual fun rdpSendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) {
        IosPlatformRustBridge.rdpSendWheel(x, y, deltaX, deltaY)
    }

    actual fun rdpSendKey(keyCode: Int, pressed: Boolean) {
        IosPlatformRustBridge.rdpSendKey(keyCode, pressed)
    }

    actual fun rdpListDisplays(): List<RustRdpDisplay> = IosPlatformRustBridge.rdpListDisplays()

    actual fun rdpSelectDisplay(index: Int) {
        IosPlatformRustBridge.rdpSelectDisplay(index)
    }

    actual fun rdpSendClipboardText(text: String) {
        IosPlatformRustBridge.rdpSendClipboardText(text)
    }

    actual fun rdpSendClipboardImage(data: ByteArray, mimeType: String?) {
        IosPlatformRustBridge.rdpSendClipboardImage(data, mimeType)
    }

    actual fun rdpRequestRemoteClipboard() {
        IosPlatformRustBridge.rdpRequestRemoteClipboard()
    }

    actual fun rdpPollClipboardText(): String? = IosPlatformRustBridge.rdpPollClipboardText()

    actual fun rdpPollClipboardImage(): ByteArray? = IosPlatformRustBridge.rdpPollClipboardImage()

    actual fun rdpPollAudioPcm(): List<ByteArray> = IosPlatformRustBridge.rdpPollAudioPcm()

    actual fun rdpShareListDirectory(path: String): RustSftpListing = IosPlatformRustBridge.rdpShareListDirectory(path)

    actual fun rdpShareReadBytes(remotePath: String, maxBytes: Long): ByteArray =
        IosPlatformRustBridge.rdpShareReadBytes(remotePath, maxBytes)

    actual fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long = IosPlatformRustBridge.rdpShareWriteBytes(data, remotePath)

    actual fun rdpShareUploadLocal(localPath: String, remotePath: String): Long =
        IosPlatformRustBridge.rdpShareUploadLocal(localPath, remotePath)

    actual fun rdpShareDownload(remotePath: String, localPath: String): Long = IosPlatformRustBridge.rdpShareDownload(remotePath, localPath)

    actual fun rdpSftpOpen(config: VncSshConfig) {
        IosPlatformRustBridge.rdpSftpOpen(config)
    }

    actual fun rdpSftpClose() {
        IosPlatformRustBridge.rdpSftpClose()
    }

    actual fun rdpSftpIsOpen(): Boolean = IosPlatformRustBridge.rdpSftpIsOpen()

    actual fun rdpSftpList(path: String): RustSftpListing = IosPlatformRustBridge.rdpSftpList(path)

    actual fun rdpSftpDownload(remotePath: String, localPath: String): Long = IosPlatformRustBridge.rdpSftpDownload(remotePath, localPath)

    actual fun rdpSftpUpload(localPath: String, remotePath: String): Long = IosPlatformRustBridge.rdpSftpUpload(localPath, remotePath)
}
