package com.lumina.engine.platform

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

private fun defaultHostCertPath(): File {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".lumina/host-cert.der").apply { parentFile?.mkdirs() }
}

actual fun resolveHostCertPath(configPath: String): String {
    val direct = File(configPath)
    if (direct.isAbsolute && direct.exists()) return direct.absolutePath

    // Packaged app: never depend on a source checkout; use ~/.lumina.
    val packaged = System.getProperty("compose.application.resources.dir") != null
    if (!packaged) {
        val resolved = findProjectRoot().resolve(configPath)
        if (resolved.toFile().exists()) return resolved.toAbsolutePath().toString()
    }

    val userCert = defaultHostCertPath()
    return userCert.absolutePath
}

private fun findProjectRoot(): Path {
    var current = Paths.get(System.getProperty("user.dir")).toAbsolutePath()
    repeat(6) {
        if (current.resolve("rust/Cargo.toml").toFile().exists()) {
            return current
        }
        current = current.parent ?: return Paths.get(System.getProperty("user.dir"))
    }
    return Paths.get(System.getProperty("user.dir"))
}

actual fun resolveIncomingDirectory(): String {
    // Resolve only the OS-provided app base alias, never the incoming or journal leaf.
    val home = Paths.get(checkNotNull(System.getProperty("user.home"))).toRealPath()
    return ensureDirectory(home.resolve(".lumina/incoming").toString())
}

actual fun resolveUploadStagingDirectory(): String {
    val home = System.getProperty("user.home") ?: "."
    return ensureDirectory(File(home, ".lumina/upload-staging").absolutePath)
}

actual fun resolveFolderReceiveCache(): String = privateFolderReceiveCache(Paths.get(resolveUploadStagingDirectory()))

internal actual fun resolveReceivedCatalogRoot(): String =
    Paths.get(checkNotNull(System.getProperty("user.home"))).toRealPath().resolve(".lumina/received-catalog").toString()

actual fun thisDeviceName(): String {
    val os = System.getProperty("os.name").orEmpty()
    if (os.contains("mac", ignoreCase = true)) {
        // The Sharing name ("Bernardo's MacBook Pro"), not the network host name.
        runCatching {
            val process = ProcessBuilder("scutil", "--get", "ComputerName").redirectErrorStream(true).start()
            val name = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor() == 0 && name.isNotBlank()) return name
        }
    }
    val host = System.getenv("HOSTNAME") ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
    return host?.substringBefore('.')?.takeIf { it.isNotBlank() } ?: "Computer"
}
