package com.lumina.engine.platform

import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.UniffiBridgeCore

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = UniffiBridgeCore.mdnsDiscoverHosts(timeoutMs)

    actual fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = UniffiBridgeCore.vncDiscoverHosts(timeoutMs)

    actual fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        UniffiBridgeCore.mdnsAdvertise(hostId, name, port, platform)
    }

    actual fun mdnsStopAdvertising() {
        UniffiBridgeCore.mdnsStopAdvertising()
    }

    actual fun vncConnect(endpoint: String, password: String?) {
        UniffiBridgeCore.vncConnect(endpoint, password)
    }

    actual fun vncConnectConfig(options: VncConnectOptions) {
        UniffiBridgeCore.vncConnectConfig(
            uniffi.lumina_ffi.LuminaVncConnectConfig(
                endpoint = options.endpoint,
                password = options.password,
                username = options.username,
                authMode = options.authMode,
                ssh =
                options.sshTunnel?.let { ssh ->
                    uniffi.lumina_ffi.LuminaVncSshConfig(
                        host = ssh.host,
                        port = ssh.port.toUShort(),
                        username = ssh.username,
                        password = ssh.password,
                        privateKeyPath = ssh.privateKeyPath,
                        remoteHost = ssh.remoteHost,
                        remotePort = ssh.remotePort.toUShort().takeIf { ssh.remotePort > 0 },
                    )
                },
                useTls = options.useTls,
                pinnedFingerprint = options.pinnedFingerprint,
            ),
        )
    }

    actual fun vncDisconnect() {
        UniffiBridgeCore.vncDisconnect()
    }

    actual fun vncWidth(): Int = UniffiBridgeCore.vncWidth()

    actual fun vncHeight(): Int = UniffiBridgeCore.vncHeight()

    actual fun vncDesktopName(): String = UniffiBridgeCore.vncDesktopName()

    actual fun vncListDisplays(): List<RustVncDisplay> = UniffiBridgeCore.vncListDisplays()

    actual fun vncSelectDisplay(index: Int) {
        UniffiBridgeCore.vncSelectDisplay(index)
    }

    actual fun vncRequestFrame() {
        UniffiBridgeCore.vncRequestFrame()
    }

    actual fun vncPoll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): VideoFrame? =
        UniffiBridgeCore.vncPoll(onClipboard, onClipboardImage)

    actual fun vncCursorRgba(): RustVncCursor? = UniffiBridgeCore.vncCursorRgba()

    actual fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        UniffiBridgeCore.vncSendPointer(x, y, buttonMask)
    }

    actual fun vncSendKey(keySym: Int, pressed: Boolean) {
        UniffiBridgeCore.vncSendKey(keySym, pressed)
    }

    actual fun vncSendClipboard(text: String) {
        UniffiBridgeCore.vncSendClipboard(text)
    }

    actual fun vncSendClipboardImage(data: ByteArray, mimeType: String?) {
        UniffiBridgeCore.vncSendClipboardImage(data, mimeType)
    }

    actual fun vncFileChannelOpen(hostAddr: String, certPath: String, credential: String?) {
        UniffiBridgeCore.vncFileChannelOpen(hostAddr, certPath, credential)
    }

    actual fun vncFileChannelClose() {
        UniffiBridgeCore.vncFileChannelClose()
    }

    actual fun vncFileChannelIsOpen(): Boolean = UniffiBridgeCore.vncFileChannelIsOpen()

    actual fun vncFileChannelSetIncomingDirectory(path: String) {
        UniffiBridgeCore.vncFileChannelSetIncomingDirectory(path)
    }

    actual fun vncFileChannelStartProgressPump(onProgress: (String, Long, Long) -> Unit) {
        UniffiBridgeCore.vncFileChannelStartProgressPump(onProgress)
    }

    actual fun vncStopFileProgressPump(sessionId: String) {
        UniffiBridgeCore.vncStopFileProgressPump(sessionId)
    }

    actual fun vncFileChannelStartTransfer(path: String, direction: String): String =
        UniffiBridgeCore.vncFileChannelStartTransfer(path, direction)

    actual fun vncFileChannelRequestDownload(remotePath: String): String = UniffiBridgeCore.vncFileChannelRequestDownload(remotePath)

    actual fun vncSftpOpen(config: VncSshConfig) {
        UniffiBridgeCore.vncSftpOpen(config)
    }

    actual fun vncSftpClose() {
        UniffiBridgeCore.vncSftpClose()
    }

    actual fun vncSftpIsOpen(): Boolean = UniffiBridgeCore.vncSftpIsOpen()

    actual fun vncSftpList(path: String): RustSftpListing = UniffiBridgeCore.vncSftpList(path)

    actual fun vncSftpDownload(remotePath: String, localPath: String): Long = UniffiBridgeCore.vncSftpDownload(remotePath, localPath)

    actual fun vncSftpUpload(localPath: String, remotePath: String): Long = UniffiBridgeCore.vncSftpUpload(localPath, remotePath)

    actual fun vncSftpUploadBytes(data: ByteArray, remotePath: String): Long = UniffiBridgeCore.vncSftpUploadBytes(data, remotePath)

    actual fun vncSftpReadBytes(remotePath: String, maxBytes: Long): ByteArray? = UniffiBridgeCore.vncSftpReadBytes(remotePath, maxBytes)

    actual fun vncSshExec(command: String): RustSshExecResult = UniffiBridgeCore.vncSshExec(command)

    actual fun rdpConnectConfig(options: RdpConnectOptions) {
        UniffiBridgeCore.rdpConnectConfig(
            uniffi.lumina_ffi.LuminaRdpConnectConfig(
                host = options.host,
                port = options.port.toUShort(),
                username = options.username,
                password = options.password,
                domain = options.domain,
                width = options.width.toUShort(),
                height = options.height.toUShort(),
                pinnedFingerprint = options.pinnedFingerprint,
            ),
        )
    }

    actual fun rdpDisconnect() {
        UniffiBridgeCore.rdpDisconnect()
    }

    actual fun rdpWidth(): Int = UniffiBridgeCore.rdpWidth()

    actual fun rdpHeight(): Int = UniffiBridgeCore.rdpHeight()

    actual fun rdpDesktopName(): String = UniffiBridgeCore.rdpDesktopName()

    actual fun rdpRequestFrame() {
        UniffiBridgeCore.rdpRequestFrame()
    }

    actual fun rdpPoll(): VideoFrame? = UniffiBridgeCore.rdpPoll()

    actual fun rdpSendPointer(x: Int, y: Int, buttonMask: Int) {
        UniffiBridgeCore.rdpSendPointer(x, y, buttonMask)
    }

    actual fun rdpSendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int) {
        UniffiBridgeCore.rdpSendWheel(x, y, deltaX, deltaY)
    }

    actual fun rdpSendKey(keyCode: Int, pressed: Boolean) {
        UniffiBridgeCore.rdpSendKey(keyCode, pressed)
    }

    actual fun rdpListDisplays(): List<RustRdpDisplay> = UniffiBridgeCore.rdpListDisplays()

    actual fun rdpSelectDisplay(index: Int) {
        UniffiBridgeCore.rdpSelectDisplay(index)
    }

    actual fun rdpSendClipboardText(text: String) {
        UniffiBridgeCore.rdpSendClipboardText(text)
    }

    actual fun rdpSendClipboardImage(data: ByteArray, mimeType: String?) {
        UniffiBridgeCore.rdpSendClipboardImage(data, mimeType)
    }

    actual fun rdpRequestRemoteClipboard() {
        UniffiBridgeCore.rdpRequestRemoteClipboard()
    }

    actual fun rdpPollClipboardText(): String? = UniffiBridgeCore.rdpPollClipboardText()

    actual fun rdpPollClipboardImage(): ByteArray? = UniffiBridgeCore.rdpPollClipboardImage()

    actual fun rdpPollAudioPcm(): List<ByteArray> = UniffiBridgeCore.rdpPollAudioPcm()

    actual fun rdpShareListDirectory(path: String): RustSftpListing = UniffiBridgeCore.rdpShareListDirectory(path)

    actual fun rdpShareReadBytes(remotePath: String, maxBytes: Long): ByteArray = UniffiBridgeCore.rdpShareReadBytes(remotePath, maxBytes)

    actual fun rdpShareWriteBytes(data: ByteArray, remotePath: String): Long = UniffiBridgeCore.rdpShareWriteBytes(data, remotePath)

    actual fun rdpShareUploadLocal(localPath: String, remotePath: String): Long =
        UniffiBridgeCore.rdpShareUploadLocal(localPath, remotePath)

    actual fun rdpShareDownload(remotePath: String, localPath: String): Long = UniffiBridgeCore.rdpShareDownload(remotePath, localPath)

    actual fun rdpSftpOpen(config: VncSshConfig) {
        UniffiBridgeCore.rdpSftpOpen(config)
    }

    actual fun rdpSftpClose() {
        UniffiBridgeCore.rdpSftpClose()
    }

    actual fun rdpSftpIsOpen(): Boolean = UniffiBridgeCore.rdpSftpIsOpen()

    actual fun rdpSftpList(path: String): RustSftpListing = UniffiBridgeCore.rdpSftpList(path)

    actual fun rdpSftpDownload(remotePath: String, localPath: String): Long = UniffiBridgeCore.rdpSftpDownload(remotePath, localPath)

    actual fun rdpSftpUpload(localPath: String, remotePath: String): Long = UniffiBridgeCore.rdpSftpUpload(localPath, remotePath)
}
