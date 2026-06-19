package com.luminaflex.engine.platform

import com.luminaflex.domain.model.RemoteDisplay

data class VncSshConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String? = null,
    val privateKeyPath: String? = null,
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int = 5900,
)

data class VncConnectOptions(
    val endpoint: String,
    val password: String? = null,
    val username: String? = null,
    val authMode: String = "AUTO",
    val sshTunnel: VncSshConfig? = null,
    val useTls: Boolean = false,
)

data class RustSftpEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
)

data class RustSftpListing(
    val currentPath: String,
    val parentPath: String?,
    val entries: List<RustSftpEntry>,
)

data class RustVncDisplay(
    val index: Int,
    val width: Int,
    val height: Int,
    val name: String,
    val primary: Boolean,
)

fun RustVncDisplay.toRemoteDisplay(): RemoteDisplay = RemoteDisplay(
    index = index,
    width = width,
    height = height,
    name = name,
    primary = primary,
)

data class RustRdpDisplay(
    val index: Int,
    val width: Int,
    val height: Int,
    val name: String,
    val primary: Boolean,
)

fun RustRdpDisplay.toRemoteDisplay(): RemoteDisplay = RemoteDisplay(
    index = index,
    width = width,
    height = height,
    name = name,
    primary = primary,
)

data class RustSshExecResult(
    val exitCode: Int,
    val output: String,
)