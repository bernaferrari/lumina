package com.lumina.hostagent

import com.lumina.domain.model.HostPowerAction
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Launches the Rust lumina-host-agent binary bundled with the distribution.
 * Works on macOS, Linux, and Windows.
 */
object HostAgentLauncher {
    data class Config(
        val bindAddress: String = "0.0.0.0:4433",
        val hostId: String = "lumina-host",
        val relayUrl: String? = null,
        val relayDeviceId: String? = null,
        val relayDeviceToken: String? = null,
        val relayDeviceTokenFile: String? = null,
        val fps: Int = 60,
        val displayIndex: Int = 0,
        val maxWidth: Int = 1920,
        val maxHeight: Int = 1080,
        val bitrateKbps: Int = 12_000,
        val colorSpace: String = "SRGB",
        /** rav1e 0 = best quality, 10 = fastest (default for remote desktop). */
        val speedPreset: Int = 10,
        /** H264 on Windows (Media Foundation) is preferred for realtime desktop capture. */
        val codec: String = defaultHostCodec(),
        val onDisconnect: HostPowerAction = HostPowerAction.NONE,
        val certOut: String? = null,
        val audio: Boolean = false,
        val nearbyEnabled: Boolean = true,
        val identityDir: String? = null,
        val trustStore: String? = null,
        /** Application sharing never admits an unpaired or migration-password viewer. */
        val requirePairing: Boolean = true,
        val devicePasswordFile: String? = null,
        val sharingState: String? = null,
        /** Auto-disconnect after this many idle minutes; 0 = unlimited (omit flag). */
        val idleTimeoutMinutes: Int = 0,
        /** Hard cap on a single session's duration in minutes; 0 = unlimited (omit flag). */
        val maxSessionMinutes: Int = 0,
        /** Viewer source ranges accepted by the host. Empty = allow all. */
        val allowCidrs: List<String> = emptyList(),
        /** When true, host may execute reboot/shutdown/lock/logoff requested by the viewer. */
        val allowPowerActions: Boolean = false,
        /** Companion capability opt-ins (must match the raw host / sharing-service flags). */
        val allowAppLaunch: Boolean = false,
        val allowTheme: Boolean = false,
        val allowSystem: Boolean = false,
    ) {
        companion object {
            fun fromStreaming(settings: StreamingSettings): Config {
                val profile = StreamQualityProfiles.resolve(settings)
                return Config(
                    fps = profile.targetFps,
                    maxWidth = profile.resolution.width,
                    maxHeight = profile.resolution.height,
                    bitrateKbps = profile.targetBitrateKbps,
                    colorSpace = profile.colorSpace.name,
                )
            }
        }
    }

    fun binaryPath(): File {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val suffix =
            when {
                os.contains("win") -> ".exe"
                else -> ""
            }
        val platform =
            when {
                os.contains("mac") -> "macos-$arch"
                os.contains("win") -> "windows-$arch"
                else -> "linux-$arch"
            }
        val name = "lumina-host-agent-$platform$suffix"
        val plain = "lumina-host-agent$suffix"
        val packagedResources = System.getProperty("compose.application.resources.dir")?.let(::File)
        val candidates = mutableListOf<File>()
        // Packaged Compose desktop app resources (jpackage).
        packagedResources?.let { dir ->
            candidates += File(dir, "bin/$name")
            candidates += File(dir, "bin/$plain")
            candidates += File(dir, name)
            candidates += File(dir, plain)
        }
        // Dev / host-bundle layouts.
        candidates += File("bin/$name")
        candidates += File("bin/$plain")
        candidates += File(name)
        candidates += File(plain)
        // Also check rust release output during development.
        candidates += File("rust/target/release/$plain")
        candidates += File("../rust/target/release/$plain")
        val binary = candidates.firstOrNull(File::isFile)
            ?: throw IllegalStateException(
                "lumina-host-agent binary not found (looked for $name / $plain under " +
                    "compose resources, bin/, and rust/target/release). " +
                    "Run ./scripts/build-rust.sh release or package-desktop.sh first.",
            )
        if (packagedResources != null && binary.toPath().startsWith(packagedResources.toPath())) {
            return installPackagedBinary(binary, plain)
        }
        check(binary.canExecute()) {
            "lumina-host-agent is not executable: ${binary.absolutePath}"
        }
        return binary
    }

    private fun installPackagedBinary(source: File, fileName: String): File {
        val userHome = System.getProperty("user.home") ?: "."
        val installDirectory = File(userHome, ".lumina/bin").apply { mkdirs() }
        check(installDirectory.isDirectory) {
            "Could not create Lumina runtime directory: ${installDirectory.absolutePath}"
        }
        val installed = File(installDirectory, fileName)
        // Status polling must not replace a running executable. Compare content,
        // then replace the inode atomically only when a packaged update changed it.
        if (installed.isFile && Files.mismatch(source.toPath(), installed.toPath()) == -1L) return installed
        val staged = Files.createTempFile(installDirectory.toPath(), ".host-agent-", ".next")
        try {
            Files.copy(source.toPath(), staged, StandardCopyOption.REPLACE_EXISTING)
            if (!System.getProperty("os.name").lowercase().contains("win")) {
                check(staged.toFile().setExecutable(true, true)) { "Could not make the staged host executable." }
            }
            Files.move(staged, installed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
        if (!System.getProperty("os.name").lowercase().contains("win")) {
            check(installed.setExecutable(true, true) && installed.canExecute()) {
                "Could not make the Lumina host executable: ${installed.absolutePath}"
            }
        }
        return installed
    }

    fun buildCommand(config: Config): List<String> = listOf(binaryPath().absolutePath) + buildArguments(config)

    fun buildArguments(config: Config): List<String> = buildList {
        add("--bind")
        add(config.bindAddress)
        add("--host-id")
        add(config.hostId)
        add("--fps")
        add(config.fps.toString())
        add("--bitrate-kbps")
        add(config.bitrateKbps.toString())
        add("--max-width")
        add(config.maxWidth.toString())
        add("--max-height")
        add(config.maxHeight.toString())
        add("--color-space")
        add(config.colorSpace)
        add("--display")
        add(config.displayIndex.toString())
        add("--speed-preset")
        add(config.speedPreset.coerceIn(0, 10).toString())
        add("--codec")
        add(config.codec.lowercase())
        add("--on-disconnect")
        add(config.onDisconnect.toCliFlag())
        config.certOut?.let { path ->
            add("--cert-out")
            add(path)
        }
        config.relayUrl?.let { url ->
            add("--relay")
            add(url)
        }
        config.relayDeviceId?.let { id ->
            add("--relay-device-id")
            add(id)
        }
        config.relayDeviceToken?.let { token ->
            add("--relay-device-token")
            add(token)
        }
        if (!config.nearbyEnabled) add("--no-nearby")
        if (config.requirePairing) add("--require-pairing")
        listOf(
            "--relay-device-token-file" to config.relayDeviceTokenFile,
            "--identity-dir" to config.identityDir,
            "--trust-store" to config.trustStore,
            "--device-password-file" to config.devicePasswordFile,
            "--sharing-state" to config.sharingState,
        ).forEach { (flag, value) ->
            if (value != null) {
                add(flag)
                add(value)
            }
        }
        if (config.audio) {
            add("--audio")
        }
        if (config.idleTimeoutMinutes > 0) {
            add("--idle-timeout-minutes")
            add(config.idleTimeoutMinutes.toString())
        }
        if (config.maxSessionMinutes > 0) {
            add("--max-session-minutes")
            add(config.maxSessionMinutes.toString())
        }
        config.allowCidrs.forEach { cidr ->
            add("--allow-cidr")
            add(cidr)
        }
        if (config.allowPowerActions) {
            add("--allow-power-actions")
        }
        if (config.allowAppLaunch) add("--allow-app-launch")
        if (config.allowTheme) add("--allow-theme")
        if (config.allowSystem) add("--allow-system")
    }

    fun start(config: Config): ProcessBuilder = ProcessBuilder(buildCommand(config))
        .redirectErrorStream(true)
        .directory(File("."))
}

private fun defaultHostCodec(): String {
    val os = System.getProperty("os.name").lowercase()
    // H.264 is hardware-encoded on Windows and Mac (VideoToolbox) and decoded by every viewer;
    // AV1 encode is software on almost every Mac and heavy on the CPU.
    return if (os.contains("win") || os.contains("mac")) "h264" else "av1"
}

private fun HostPowerAction.toCliFlag(): String = when (this) {
    HostPowerAction.NONE -> "none"
    HostPowerAction.LOCK -> "lock"
    HostPowerAction.SLEEP -> "sleep"
    HostPowerAction.SHUTDOWN -> "shutdown"
}
