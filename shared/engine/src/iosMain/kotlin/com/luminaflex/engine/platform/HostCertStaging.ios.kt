@file:OptIn(kotlinx.cinterop.BetaInteropApi::class)

package com.luminaflex.engine.platform

import platform.Foundation.NSData
import platform.Foundation.create
import platform.Foundation.writeToFile

actual fun stageRelayHostCert(base64: String): String? = runCatching {
    val decoded =
        NSData.create(base64EncodedString = base64.trim(), options = 0u)
            ?: error("invalid base64")
    val path = "${resolveUploadStagingDirectory()}/relay_host_cert.der"
    decoded.writeToFile(path, atomically = true)
    path
}.getOrNull()
