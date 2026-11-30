package com.lumina.engine.platform

import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.VideoFrame

internal data class RdpDesktop(val width: Int, val height: Int, val name: String, val displays: List<RustRdpDisplay>)

/** All operations address the RDP connection returned by open, including its share and SSH sidecars. */
internal interface OwnedRdpSession {
    fun close()
    fun desktop(): RdpDesktop
    fun requestFrame()
    fun poll(): VideoFrame?
    fun sendPointer(x: Int, y: Int, buttonMask: Int)
    fun sendWheel(x: Int, y: Int, deltaX: Int, deltaY: Int)
    fun sendKey(keyCode: Int, pressed: Boolean)
    fun sendText(text: String)
    fun sendClipboardText(text: String)
    fun sendClipboardImage(data: ByteArray, mimeType: String?)
    fun requestRemoteClipboard()
    fun pollClipboardText(): String?
    fun pollClipboardImage(): ByteArray?
    fun shareListDirectory(path: String): RustSftpListing
    fun shareReadBytes(remotePath: String, maxBytes: Long): ByteArray
    fun shareWriteBytes(data: ByteArray, remotePath: String): Long
    fun shareUploadLocal(localPath: String, remotePath: String): Long
    fun shareDownload(remotePath: String, localPath: String): Long
    fun receiveFile(path: String, fileName: String, localPath: String): NativeDownloadReceipt
    fun sftpOpen(config: VncSshConfig)
    fun sftpClose()
    fun sftpIsOpen(): Boolean
    fun sftpList(path: String): RustSftpListing
    fun sftpDownload(remotePath: String, localPath: String): Long
    fun sftpUpload(localPath: String, remotePath: String): Long
}
