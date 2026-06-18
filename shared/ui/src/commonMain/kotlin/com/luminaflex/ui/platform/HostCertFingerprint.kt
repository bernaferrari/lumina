package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveHostCertPath
import okio.FileSystem
import okio.Path.Companion.toPath

fun readHostCertFingerprint(): String? = runCatching {
    val path = resolveHostCertPath("host-cert.der").toPath()
    if (!FileSystem.SYSTEM.exists(path)) return null
    val bytes = FileSystem.SYSTEM.read(path) { readByteArray() }
    formatCertFingerprint(sha256Bytes(bytes))
}.getOrNull()

expect fun sha256Bytes(data: ByteArray): ByteArray

private fun formatCertFingerprint(digest: ByteArray): String =
    digest.joinToString(":") { byte ->
        val value = byte.toInt() and 0xFF
        val hex = value.toString(16).uppercase()
        if (hex.length == 1) "0$hex" else hex
    }