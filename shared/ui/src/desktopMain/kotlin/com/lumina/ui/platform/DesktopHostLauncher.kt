package com.lumina.ui.platform

import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.hostagent.HostAgentLauncher
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object DesktopHostLauncher : KoinComponent {
    private val configRepository: ConfigRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var hostProcess: Process? = null
    private val linux = System.getProperty("os.name").lowercase().contains("linux")
    val continuesInBackground: Boolean get() = linux
    private val runtime = if (linux) File(System.getenv("XDG_CONFIG_HOME") ?: File(System.getProperty("user.home"), ".config").path, "lumina/sharing") else File(System.getProperty("user.home"), ".lumina/sharing")
    private fun privateWrite(file: File, value: String) {
        file.parentFile.mkdirs()
        if (!file.exists()) {
            if (File.separatorChar == '/') Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else Files.createFile(file.toPath())
        }
        check(!Files.isSymbolicLink(file.toPath())) { "Sharing credentials cannot be symbolic links." }
        if (File.separatorChar == '/') Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
        file.writeText(value)
    }
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    private val _nearbyEnabled = MutableStateFlow(true)
    val nearbyEnabled = _nearbyEnabled.asStateFlow()
    private val _nearbyReady = MutableStateFlow(false)
    val nearbyReady = _nearbyReady.asStateFlow()
    private val _port = MutableStateFlow(4433)
    val port = _port.asStateFlow()
    private val _fingerprint = MutableStateFlow<String?>(null)
    /** SHA-256 of the sharing certificate while sharing runs; viewers compare it on first connect. */
    val fingerprint = _fingerprint.asStateFlow()
    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage = _statusMessage.asStateFlow()
    init { scope.launch { while (isActive) { refreshStatus(); delay(2000) } } }

    private fun runCommand(arguments: List<String>): String {
        val process = ProcessBuilder(listOf(HostAgentLauncher.binaryPath().absolutePath) + arguments).redirectErrorStream(true).start()
        val outputBuffer = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().use { input ->
                input.forEachLine { line -> synchronized(outputBuffer) {
                    outputBuffer.appendLine(line)
                    if (outputBuffer.length > 16_384) outputBuffer.delete(0, outputBuffer.length - 16_384)
                } }
            }
        }.apply { isDaemon = true; start() }
        if (!process.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Sharing command timed out. Try again.")
        }
        reader.join(1000)
        val output = synchronized(outputBuffer) { outputBuffer.toString() }
        check(process.exitValue() == 0) { output.takeLast(1500).ifBlank { "Sharing command failed." } }
        return output
    }
    suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        runCatching {
            if (linux) {
                val state = Json.parseToJsonElement(runCommand(listOf("sharing", "status")).trim()).jsonObject
                _port.value = state["port"]?.jsonPrimitive?.intOrNull ?: 4433
                _isRunning.value = state["running"]?.jsonPrimitive?.booleanOrNull == true
                _nearbyEnabled.value = state["nearbyEnabled"]?.jsonPrimitive?.booleanOrNull != false
                _nearbyReady.value = state["nearbyReady"]?.jsonPrimitive?.booleanOrNull == true
                _fingerprint.value = state["fingerprint"]?.jsonPrimitive?.contentOrNull?.takeIf { _isRunning.value }
            } else {
                val process = hostProcess
                val stateFile = File(runtime, "state.json")
                val state = if (process?.isAlive == true && stateFile.isFile) {
                    Json.parseToJsonElement(stateFile.readText()).jsonObject
                } else null
                // This is listener readiness, not a guarantee that screen capture
                // permissions have been granted or that a viewer can reach it.
                _isRunning.value = process?.isAlive == true && state?.get("pid")?.jsonPrimitive?.longOrNull == process.pid()
                _nearbyReady.value = _isRunning.value && state?.get("nearbyReady")?.jsonPrimitive?.booleanOrNull == true
                if (_isRunning.value) _port.value = state?.get("port")?.jsonPrimitive?.intOrNull ?: 4433
                _fingerprint.value = state?.get("fingerprint")?.jsonPrimitive?.contentOrNull?.takeIf { _isRunning.value }
            }
        }.onFailure { _isRunning.value = false; _nearbyReady.value = false; _fingerprint.value = null; _statusMessage.value = it.message }
    }
    suspend fun setNearbyEnabled(enabled: Boolean) = withContext(Dispatchers.IO) { mutex.withLock {
        check(!_isRunning.value && hostProcess?.isAlive != true) { "Stop sharing before changing nearby visibility." }
        if (linux) runCommand(listOf("sharing", "nearby", if (enabled) "on" else "off"))
        _nearbyEnabled.value = enabled
    } }
    suspend fun startFromSettings(streaming: StreamingSettings) = withContext(Dispatchers.IO) { mutex.withLock {
        if (_isRunning.value || hostProcess?.isAlive == true) return@withLock
        _statusMessage.value = null
        val app = configRepository.getConfig()
        app.connectivity.relayDeviceToken?.takeIf { it.isNotBlank() }?.let { privateWrite(File(runtime, "relay-token"), it) }
        app.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }?.let { privateWrite(File(runtime, "password"), it) }
        var config = HostAgentLauncher.Config.fromStreaming(streaming).copy(
            relayUrl = app.connectivity.relayUrl, relayDeviceId = app.connectivity.relayDeviceId,
            relayDeviceTokenFile = app.connectivity.relayDeviceToken?.takeIf { it.isNotBlank() }?.let { File(runtime, "relay-token").path },
            onDisconnect = app.security.onDisconnectAction, audio = app.features.sessionAudio,
            idleTimeoutMinutes = app.security.idleTimeoutMinutes, maxSessionMinutes = app.security.maxSessionMinutes,
            allowCidrs = app.security.allowCidrList,
        )
        if (linux) {
            runCommand(listOf("sharing", "start", "--") + HostAgentLauncher.buildArguments(config))
        } else {
            runtime.mkdirs()
            val password = File(runtime, "password")
            if (!password.exists()) {
                val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val path = password.toPath()
                if (File.separatorChar == '/') Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else Files.createFile(path)
                password.writeText(Base64.getEncoder().encodeToString(bytes))
            }
            File(runtime, "state.json").delete()
            config = config.copy(nearbyEnabled = _nearbyEnabled.value, identityDir = File(runtime, "identity").path, trustStore = File(runtime, "identity/device-trust.json").path,
                devicePasswordFile = password.path, sharingState = File(runtime, "state.json").path, certOut = resolveHostCertPath("host-cert.der"))
            val process = HostAgentLauncher.start(config).start()
            hostProcess = process
            scope.launch { process.inputStream.bufferedReader().forEachLine { /* Drain without exposing credentials or user paths. */ }; process.waitFor(); refreshStatus() }
        }
        repeat(30) { refreshStatus(); if (_isRunning.value) return@withLock; delay(100) }
        error("Sharing is still starting. Check sharing status in a moment.")
    } }
    suspend fun exportPairing(address: String, output: File) = withContext(Dispatchers.IO) {
        check(_isRunning.value) { "Start sharing first." }
        if (linux) runCommand(listOf("sharing", "pair", "--address", address, "--output", output.absolutePath))
        else runCommand(listOf("--identity-dir", File(runtime, "identity").path, "--trust-store", File(runtime, "identity/device-trust.json").path,
            "--device-password-file", File(runtime, "password").path, "--pairing-device-id", "viewer-${java.util.UUID.randomUUID()}", "--advertise-address", address, "--export-pairing", output.absolutePath))
        Unit
    }
    suspend fun stopSharing() = withContext(Dispatchers.IO) { mutex.withLock {
        if (linux) runCommand(listOf("sharing", "stop")) else {
            hostProcess?.let { process ->
                process.destroy()
                if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    check(process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { "Sharing could not stop. Try again." }
                }
            }
            hostProcess = null
        }
        _isRunning.value = false; _nearbyReady.value = false; _statusMessage.value = null
    } }
    fun stop() { scope.launch { runCatching { stopSharing() }.onFailure { _statusMessage.value = it.message } } }
    fun shutdown() { if (!linux) hostProcess?.destroy(); scope.cancel() }
}
