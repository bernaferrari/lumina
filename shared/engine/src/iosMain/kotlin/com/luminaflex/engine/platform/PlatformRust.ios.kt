package com.luminaflex.engine.platform

import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.engine.rust.IosPlatformRustBridge

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> =
        IosPlatformRustBridge.mdnsDiscoverHosts(timeoutMs)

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

    actual fun vncPoll(onClipboard: (String) -> Unit): VideoFrame? =
        IosPlatformRustBridge.vncPoll(onClipboard)

    actual fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosPlatformRustBridge.vncSendPointer(x, y, buttonMask)
    }

    actual fun vncSendKey(keySym: Int, pressed: Boolean) {
        IosPlatformRustBridge.vncSendKey(keySym, pressed)
    }

    actual fun vncSendClipboard(text: String) {
        IosPlatformRustBridge.vncSendClipboard(text)
    }

    actual fun vncFileChannelOpen(hostAddr: String, certPath: String) {
        IosPlatformRustBridge.vncFileChannelOpen(hostAddr, certPath)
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

    actual fun vncFileChannelStartTransfer(path: String, direction: String): String =
        IosPlatformRustBridge.vncFileChannelStartTransfer(path, direction)

    actual fun vncFileChannelRequestDownload(remotePath: String): String =
        IosPlatformRustBridge.vncFileChannelRequestDownload(remotePath)

    actual fun vncSftpOpen(config: VncSshConfig) {
        IosPlatformRustBridge.vncSftpOpen(config)
    }

    actual fun vncSftpClose() {
        IosPlatformRustBridge.vncSftpClose()
    }

    actual fun vncSftpIsOpen(): Boolean = IosPlatformRustBridge.vncSftpIsOpen()

    actual fun vncSftpList(path: String): RustSftpListing =
        IosPlatformRustBridge.vncSftpList(path)

    actual fun vncSftpDownload(remotePath: String, localPath: String): Long =
        IosPlatformRustBridge.vncSftpDownload(remotePath, localPath)

    actual fun vncSftpUpload(localPath: String, remotePath: String): Long =
        IosPlatformRustBridge.vncSftpUpload(localPath, remotePath)

    actual fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long = 0L

    actual fun vncSshExec(command: String): RustSshExecResult =
        RustSshExecResult(exitCode = -1, output = "")

    actual fun rdpConnectConfig(options: RdpConnectOptions) {
        error("RDP requires rebuilding the iOS Rust xcframework with lumina-rdp")
    }

    actual fun rdpDisconnect() = Unit

    actual fun rdpWidth(): Int = 0

    actual fun rdpHeight(): Int = 0

    actual fun rdpDesktopName(): String = ""

    actual fun rdpRequestFrame() = Unit

    actual fun rdpPoll(): VideoFrame? = null

    actual fun rdpSendPointer(x: Int, y: Int, buttonMask: Int) = Unit

    actual fun rdpSendKey(keyCode: Int, pressed: Boolean) = Unit

    actual fun rdpListDisplays(): List<RustRdpDisplay> = emptyList()

    actual fun rdpSelectDisplay(index: Int) = Unit

    actual fun rdpSendClipboardText(text: String) = Unit

    actual fun rdpRequestRemoteClipboard() = Unit

    actual fun rdpPollClipboardText(): String? = null

    actual fun rdpPollAudioPcm(): List<ByteArray> = emptyList()
}