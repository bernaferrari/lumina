package com.luminaflex.engine.platform

import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
actual fun stageRelayHostCert(base64: String): String? = runCatching {
    val bytes = Base64.decode(base64.trim())
    val stagingDir = resolveUploadStagingDirectory().toPath()
    FileSystem.SYSTEM.createDirectories(stagingDir)
    val target = stagingDir / "relay_host_cert.der"
    FileSystem.SYSTEM.write(target) { write(bytes) }
    target.toString()
}.getOrNull()
