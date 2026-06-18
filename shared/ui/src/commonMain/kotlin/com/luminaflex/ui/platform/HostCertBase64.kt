package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path.Companion.toPath

fun readHostCertBase64(certPath: String): String? = runCatching {
    val resolved = resolveHostCertPath(certPath)
    val bytes = FileSystem.SYSTEM.read(resolved.toPath()) { readByteArray() }
    bytes.toByteString().base64()
}.getOrNull()

fun stageHostCertFromBase64(base64: String): String? = runCatching {
    val bytes = decodeBase64(base64.trim())
    val stagingDir = resolveUploadStagingDirectory().toPath()
    FileSystem.SYSTEM.createDirectories(stagingDir)
    val target = stagingDir / "relay_host_cert.der"
    FileSystem.SYSTEM.write(target) { write(bytes) }
    target.toString()
}.getOrNull()