package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

fun readHostCertBase64(certPath: String): String? = runCatching {
    val resolved = resolveHostCertPath(certPath)
    val bytes = FileSystem.SYSTEM.read(resolved.toPath()) { readByteArray() }
    bytes.toByteString().base64()
}.getOrNull()

@OptIn(ExperimentalEncodingApi::class)
fun stageHostCertFromBase64(base64: String): String? = runCatching {
    val bytes = Base64.decode(base64.trim())
    val stagingDir = resolveUploadStagingDirectory().toPath()
    FileSystem.SYSTEM.createDirectories(stagingDir)
    val target = stagingDir / "relay_host_cert.der"
    FileSystem.SYSTEM.write(target) { write(bytes) }
    target.toString()
}.getOrNull()
