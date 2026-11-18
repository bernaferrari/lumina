package com.lumina.engine.platform

import com.lumina.engine.protocol.NativeDownloadReceipt
import com.lumina.engine.protocol.VideoFrame

internal data class VncDesktop(val width: Int, val height: Int, val name: String, val displays: List<RustVncDisplay>)

internal data class OwnedVncFrame(val picture: VideoFrame, val viewportRevision: ULong)

/** All operations address the connection returned by open, including its SSH sidecar. */
internal interface OwnedVncSession {
    fun close()
    fun desktop(): VncDesktop
    fun selectDisplay(index: Int)
    fun poll(onClipboard: (String) -> Unit, onClipboardImage: (ByteArray) -> Unit): OwnedVncFrame?
    fun cursorChange(): RustVncCursor?
    fun sendPointer(x: Int, y: Int, buttonMask: Int, viewportRevision: ULong)
    fun sendKey(keySym: Int, pressed: Boolean, viewportRevision: ULong)
    fun sendClipboard(text: String)
    fun sendClipboardImage(data: ByteArray, mimeType: String?)
    fun sftpOpen(config: VncSshConfig)
    fun sftpIsOpen(): Boolean
    fun sftpList(path: String): RustSftpListing
    fun receiveFile(remotePath: String, fileName: String, localPath: String): NativeDownloadReceipt
    fun sftpUpload(localPath: String, remotePath: String): Long
    fun sftpUploadBytes(data: ByteArray, remotePath: String): Long
    fun sftpReadBytes(remotePath: String, maxBytes: Long): ByteArray?
    fun sshExec(command: String): RustSshExecResult
}
