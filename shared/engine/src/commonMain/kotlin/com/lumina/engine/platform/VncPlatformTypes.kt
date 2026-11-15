package com.lumina.engine.platform

import com.lumina.domain.model.RemoteDisplay

data class VncSshConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String? = null,
    val privateKeyPath: String? = null,
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int = 5900,
    val hostKeyFingerprint: String? = null,
)

data class VncConnectOptions(
    val endpoint: String,
    val password: String? = null,
    val username: String? = null,
    val authMode: String = "AUTO",
    val sshTunnel: VncSshConfig? = null,
    val useTls: Boolean = false,
    /** Trust-on-first-use SHA-256 fingerprint pin; mismatched certs are refused. */
    val pinnedFingerprint: String? = null,
)

data class RustSftpEntry(val name: String, val path: String, val isDirectory: Boolean, val sizeBytes: Long)

data class RustSftpListing(val currentPath: String, val parentPath: String?, val entries: List<RustSftpEntry>)

data class RustVncDisplay(val index: Int, val width: Int, val height: Int, val name: String, val primary: Boolean)

fun RustVncDisplay.toRemoteDisplay(): RemoteDisplay = RemoteDisplay(
    index = index,
    width = width,
    height = height,
    name = name,
    primary = primary,
)

data class RustRdpDisplay(val index: Int, val width: Int, val height: Int, val name: String, val primary: Boolean)

fun RustRdpDisplay.toRemoteDisplay(): RemoteDisplay = RemoteDisplay(
    index = index,
    width = width,
    height = height,
    name = name,
    primary = primary,
)

data class RustSshExecResult(val exitCode: Int, val output: String)

data class RustVncCursor(val width: Int, val height: Int, val hotspotX: Int, val hotspotY: Int, val rgba: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RustVncCursor) return false
        return width == other.width &&
            height == other.height &&
            hotspotX == other.hotspotX &&
            hotspotY == other.hotspotY &&
            rgba.contentEquals(other.rgba)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + hotspotX
        result = 31 * result + hotspotY
        result = 31 * result + rgba.contentHashCode()
        return result
    }
}
