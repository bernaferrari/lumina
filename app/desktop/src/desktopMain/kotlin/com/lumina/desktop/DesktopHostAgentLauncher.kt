package com.lumina.desktop

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.hostagent.HostAgentLauncher
import com.lumina.ui.platform.DesktopHostLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions

internal fun writePrivateTextAtomic(file: File, value: String) {
    val parent = file.absoluteFile.parentFile.toPath()
    Files.createDirectories(parent)
    check(!Files.isSymbolicLink(file.toPath())) { "Sharing credentials cannot be symbolic links." }
    val posix = file.toPath().fileSystem.supportedFileAttributeViews().contains("posix")
    val temporary = if (posix) {
        Files.createTempFile(
            parent,
            ".${file.name}.",
            ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
        )
    } else {
        Files.createTempFile(parent, ".${file.name}.", ".tmp")
    }
    try {
        Files.writeString(temporary, value)
        try {
            Files.move(
                temporary,
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (error: Throwable) {
        runCatching { Files.deleteIfExists(temporary) }
        throw error
    }
}

/**
 * The desktop app's [DesktopHostLauncher]: spawns and supervises the Rust host
 * agent process (or drives the Linux system daemon) and publishes its sharing
 * state. Lives here rather than in shared/ui so the ui module stays free of the
 * `:host-agent` dependency.
 */
object DesktopHostAgentLauncher : DesktopHostLauncher, KoinComponent {
    private val configRepository: ConfigRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var hostProcess: Process? = null

    @Volatile
    private var launchedRelay: DesktopRelayRoute? = null

    override fun sharingRelayId(settings: ConnectivitySettings): String? =
        launchedRelay?.matchingId(settings)

    private val linux = System.getProperty("os.name").lowercase().contains("linux")
    override val continuesInBackground: Boolean get() = linux
    private val runtime = if (linux) {
        File(
            System.getenv("XDG_CONFIG_HOME")?.let(::File)?.takeIf(File::isAbsolute)
                ?: File(System.getProperty("user.home"), ".config"),
            "lumina/sharing",
        )
    } else {
        File(System.getProperty("user.home"), ".lumina/sharing")
    }
    private fun privateWrite(file: File, value: String) {
        writePrivateTextAtomic(file, value)
    }
    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    private val _nearbyEnabled = MutableStateFlow(true)
    override val nearbyEnabled = _nearbyEnabled.asStateFlow()
    private val _nearbyReady = MutableStateFlow(false)
    override val nearbyReady = _nearbyReady.asStateFlow()
    private val _port = MutableStateFlow(4433)
    override val port = _port.asStateFlow()
    private val _fingerprint = MutableStateFlow<String?>(null)

    /** SHA-256 of the sharing certificate while sharing runs; viewers compare it on first connect. */
    override val fingerprint = _fingerprint.asStateFlow()
    private val _statusMessage = MutableStateFlow<String?>(null)

    @Volatile private var lastPollError: String? = null
    override val statusMessage = _statusMessage.asStateFlow()
    init {
        // JVM shutdown hook: quit paths tear the agent down synchronously, but
        // a hard exit (exitApplication racing a start, abnormal termination)
        // must never orphan the child process. Linux runs a system daemon
        // rather than a child, so there is nothing to reap there.
        Runtime.getRuntime().addShutdownHook(
            Thread({ if (!linux) destroyHostProcessDirectly() }, "LuminaHostAgentShutdown"),
        )
        scope.launch {
            var observed: List<FileTime?>? = null
            while (isActive) {
                if (linux) {
                    val current = listOf("state.json", "config.json").map { name ->
                        runCatching { Files.getLastModifiedTime(File(runtime, name).toPath()) }.getOrNull()
                    }
                    if (_isRunning.value || current != observed) refreshStatus()
                    observed = current
                } else {
                    refreshStatus()
                }
                delay(2000)
            }
        }
    }

    private fun runCommand(arguments: List<String>, executable: File = HostAgentLauncher.binaryPath()): String {
        val process = ProcessBuilder(listOf(executable.absolutePath) + arguments).redirectErrorStream(true).start()
        val outputBuffer = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().use { input ->
                input.forEachLine { line ->
                    synchronized(outputBuffer) {
                        outputBuffer.appendLine(line)
                        if (outputBuffer.length > 16_384) outputBuffer.delete(0, outputBuffer.length - 16_384)
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        if (!process.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
            reader.join(500)
            error("Sharing command timed out. Try again.")
        }
        reader.join(1000)
        val output = synchronized(outputBuffer) { outputBuffer.toString() }
        check(process.exitValue() == 0) { output.takeLast(1500).ifBlank { "Sharing command failed." } }
        return output
    }
    override suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        mutex.withLock { refreshStatusLocked() }
    }

    private fun refreshStatusLocked() {
        suspendRunCatching {
            if (linux) {
                val executable = HostAgentLauncher.statusBinaryPath()
                if (executable == null) {
                    check(!File(runtime, "state.json").isFile) { "Couldn’t find the sharing host executable." }
                    _isRunning.value = false
                    _nearbyReady.value = false
                    _fingerprint.value = null
                    return@suspendRunCatching
                }
                val state = Json.parseToJsonElement(runCommand(listOf("share", "status"), executable).trim()).jsonObject
                _port.value = state["port"]?.jsonPrimitive?.intOrNull ?: 4433
                val running = state["running"]?.jsonPrimitive?.booleanOrNull == true
                // The service can outlive the UI and may have started with a different registration.
                launchedRelay = if (running) linuxSharingRelay(File(runtime, "config.json")) else null
                _isRunning.value = running
                _statusMessage.value = if (running) hostReadinessWarning(state) else null
                _nearbyEnabled.value = state["nearbyEnabled"]?.jsonPrimitive?.booleanOrNull != false
                _nearbyReady.value = state["nearbyReady"]?.jsonPrimitive?.booleanOrNull == true
                _fingerprint.value = state["fingerprint"]?.jsonPrimitive?.contentOrNull?.takeIf { _isRunning.value }
            } else {
                val process = hostProcess
                val stateFile = File(runtime, "state.json")
                val state = if (process?.isAlive == true && stateFile.isFile) {
                    Json.parseToJsonElement(stateFile.readText()).jsonObject
                } else {
                    null
                }
                // This is listener readiness, not a guarantee that screen capture
                // permissions have been granted or that a viewer can reach it.
                _isRunning.value = process?.isAlive == true && state?.get("pid")?.jsonPrimitive?.longOrNull == process.pid()
                _nearbyReady.value = _isRunning.value && state?.get("nearbyReady")?.jsonPrimitive?.booleanOrNull == true
                if (_isRunning.value) _port.value = state?.get("port")?.jsonPrimitive?.intOrNull ?: 4433
                _statusMessage.value = state?.takeIf { _isRunning.value }?.let(::hostReadinessWarning)
                _fingerprint.value = state?.get("fingerprint")?.jsonPrimitive?.contentOrNull?.takeIf { _isRunning.value }
            }
        }.onSuccess {
            if (lastPollError != null && _statusMessage.value == lastPollError) _statusMessage.value = null
            lastPollError = null
        }.onFailure {
            // Linux uses a system service rather than a child process. A failed
            // status command does not establish that sharing has stopped; keep
            // the last confirmed state and report the read error.
            // Other platforms can confirm a stopped host from the child process.
            if (!linux && hostProcess?.isAlive != true) {
                _isRunning.value = false
                _nearbyReady.value = false
                _fingerprint.value = null
            }
            val message = it.message ?: "Couldn’t check sharing status."
            lastPollError = message
            _statusMessage.value = message
        }
    }
    override suspend fun setNearbyEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(!_isRunning.value && hostProcess?.isAlive != true) { "Stop sharing before changing nearby visibility." }
            if (linux) runCommand(listOf("share", "nearby", if (enabled) "on" else "off"))
            _nearbyEnabled.value = enabled
        }
    }
    override suspend fun startFromSettings(streaming: StreamingSettings) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!linux && hostProcess?.isAlive == true) {
                // A retry after the first readiness timeout must wait for the same listener.
                return@withLock awaitChildReadiness()
            }
            if (linux && _isRunning.value) return@withLock
            _statusMessage.value = null
            val app = configRepository.getConfig()
            val relay = app.connectivity.registeredDesktopRelay()
            relay?.relayDeviceToken?.let { privateWrite(File(runtime, "relay-token"), it) }
            var config = HostAgentLauncher.Config.fromStreaming(streaming).copy(
                relayUrl = relay?.relayUrl,
                relayDeviceId = relay?.relayDeviceId,
                relayDeviceTokenFile = relay?.let { File(runtime, "relay-token").path },
                onDisconnect = app.security.onDisconnectAction,
                audio = app.features.sessionAudio,
                idleTimeoutMinutes = app.security.idleTimeoutMinutes,
                maxSessionMinutes = app.security.maxSessionMinutes,
                allowCidrs = app.security.allowCidrList,
                allowAppLaunch = app.features.hostAllowAppLaunch,
                allowTheme = app.features.hostAllowTheme,
                allowSystem = app.features.hostAllowSystem,
            )
            if (linux) {
                val routing = linuxRoutingArguments(runtime, relay)
                runCommand(listOf("share", "start", "--") + HostAgentLauncher.buildArguments(config) + routing)
            } else {
                runtime.mkdirs()
                File(runtime, "state.json").delete()
                config =
                    config.copy(
                        nearbyEnabled = _nearbyEnabled.value,
                        identityDir = File(runtime, "identity").path,
                        trustStore = File(runtime, "identity/device-trust.json").path,
                        sharingState = File(runtime, "state.json").path,
                        certOut = resolveHostCertPath("host-cert.der"),
                    )
                val updateLease = com.lumina.ui.platform.desktopUpdateActivity.acquire()
                    ?: error("Finish the update in Lumina before sharing.")
                val process = try {
                    HostAgentLauncher.start(config).start()
                } catch (failure: Throwable) {
                    updateLease.close()
                    throw failure
                }
                launchedRelay = relay?.let { DesktopRelayRoute(it.relayUrl, it.relayDeviceId) }
                hostProcess = process
                // A failed log reader must not release update protection while
                // the sharing process is still alive.
                process.onExit().thenRun { updateLease.close() }
                scope.launch {
                    suspendRunCatching {
                        process.inputStream.bufferedReader().forEachLine { /* Drain without exposing credentials or user paths. */ }
                    }
                    process.waitFor()
                    refreshStatus()
                }
                return@withLock awaitChildReadiness()
            }
            awaitSharingReadiness {
                refreshStatusLocked()
                _isRunning.value
            }
        }
    }
    private suspend fun awaitChildReadiness() = awaitSharingReadiness {
        refreshStatusLocked()
        check(hostProcess?.isAlive == true) {
            "The sharing host stopped before it was ready. Check screen recording permissions and try again."
        }
        _isRunning.value
    }

    override suspend fun exportPairing(address: String, output: File) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(_isRunning.value && (linux || hostProcess?.isAlive == true)) { "Start sharing first." }
            if (linux) {
                runCommand(listOf("share", "pair", "--address", address, "--output", output.absolutePath))
            } else {
                val app = configRepository.getConfig()
                val relay = app.connectivity.takeIf { sharingRelayId(it) != null }
                val invitation = if (relay == null) {
                    app.copy(connectivity = app.connectivity.copy(relayDeviceId = null))
                } else {
                    app
                }
                relay?.relayDevicePassword?.takeIf { it.isNotBlank() }?.let {
                    privateWrite(File(runtime, "relay-routing-password"), it)
                }
                runCommand(desktopPairingArguments(runtime, address, output, invitation))
            }
            Unit
        }
    }
    override suspend fun stopSharing() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (linux) {
                runCommand(listOf("share", "stop"))
            } else {
                hostProcess?.let { process ->
                    process.destroy()
                    if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        check(process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { "Sharing could not stop. Try again." }
                    }
                }
                hostProcess = null
                launchedRelay = null
            }
            _fingerprint.value = null
            _isRunning.value = false
            _nearbyReady.value = false
            _statusMessage.value = null
        }
    }
    override fun stop() {
        scope.launch { suspendRunCatching { stopSharing() }.onFailure { _statusMessage.value = it.message } }
    }

    /**
     * Synchronous teardown for quit paths: waits (up to [timeoutMs]) for an
     * in-flight start to release the sharing mutex so the freshly launched
     * agent is destroyed too, then destroys it. Must complete before
     * exitApplication runs, or the agent is orphaned.
     */
    override fun stopSharingAndWait(timeoutMs: Long) {
        // Timeout or a failed graceful stop still owes the caller a dead child.
        runBlocking { withTimeoutOrNull(timeoutMs) { suspendRunCatching { stopSharing() }.getOrNull() } } ?: destroyHostProcessDirectly()
    }

    /** Mutex-free destroy path shared with the JVM shutdown hook. */
    private fun destroyHostProcessDirectly() {
        val process = hostProcess ?: return
        runCatching {
            process.destroy()
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        hostProcess = null
    }
}

// Passing just --relay makes the agent register again before opening its direct listener.
// The desktop owns registration. A failed registration must leave direct sharing usable.
internal fun ConnectivitySettings.registeredDesktopRelay(): ConnectivitySettings? = takeIf {
    !relayUrl.isNullOrBlank() && !relayDeviceToken.isNullOrBlank() &&
        relayDeviceId?.let { id -> id.length == 9 && id.all { it in '0'..'9' } } == true
}

internal fun linuxRoutingArguments(runtime: File, relay: ConnectivitySettings?): List<String> {
    val password = relay?.relayDevicePassword?.takeIf { it.isNotBlank() } ?: return emptyList()
    val file = File(runtime, "relay-routing-password")
    writePrivateTextAtomic(file, password)
    return listOf("--relay-routing-password-file", file.path)
}

internal fun linuxSharingRelay(config: File): DesktopRelayRoute? = runCatching {
    val arguments = Json.parseToJsonElement(config.readText()).jsonObject.getValue("arguments").jsonArray
        .map { it.jsonPrimitive.content }
    fun value(flag: String) = arguments.indexOf(flag).takeIf { it >= 0 }?.let { arguments.getOrNull(it + 1) }
    DesktopRelayRoute(value("--relay") ?: return null, value("--relay-device-id") ?: return null)
}.getOrNull()

internal fun hostReadinessWarning(state: JsonObject): String? {
    val screen = state["screenCaptureAllowed"]?.jsonPrimitive?.booleanOrNull
    val input = state["postEventsAllowed"]?.jsonPrimitive?.booleanOrNull
    val permissions = listOfNotNull(
        "Screen & System Audio Recording".takeIf { screen == false },
        "Accessibility".takeIf { input == false },
    )
    if (permissions.isNotEmpty()) {
        return "In System Settings → Privacy & Security, allow Lumina under ${permissions.joinToString(" and ")}. Then restart sharing."
    }
    return if (state["videoState"]?.jsonPrimitive?.contentOrNull == "failed") {
        "Screen capture failed. Check the display and recording permissions, then restart sharing."
    } else {
        null
    }
}

internal data class DesktopRelayRoute(val url: String?, val id: String?) {
    fun matchingId(settings: ConnectivitySettings): String? = settings.registeredDesktopRelay()
        ?.takeIf { it.relayUrl == url && it.relayDeviceId == id }
        ?.relayDeviceId
}

internal suspend fun awaitSharingReadiness(ready: () -> Boolean) {
    repeat(30) {
        if (ready()) return
        delay(100)
    }
    check(ready()) { "Sharing is still starting. Check sharing status in a moment." }
}
