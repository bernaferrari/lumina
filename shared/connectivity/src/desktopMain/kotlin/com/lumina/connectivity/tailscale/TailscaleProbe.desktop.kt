package com.lumina.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.core.annotation.Singleton
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@Singleton
actual class TailscaleProbe actual constructor() {
    private val statusCacheMutex = Mutex()
    private var cachedStatus: Pair<TimeSource.Monotonic.ValueTimeMark, TailscaleStatus>? = null

    /** Status memo lifetime; the tailscale CLI is too slow to spawn per candidate. */
    private val statusCacheTtl: Duration = 2.seconds

    /**
     * Serves a cached status for [statusCacheTtl]. Discovery and endpoint
     * resolution both call this — a single resolve pass used to spawn the
     * `tailscale status` CLI once per candidate, which the 2s memo collapses
     * into one subprocess per refresh.
     */
    actual suspend fun status(): TailscaleStatus {
        cachedStatus?.let { (checkedAt, status) ->
            if (checkedAt.elapsedNow() < statusCacheTtl) return status
        }
        return statusCacheMutex.withLock {
            cachedStatus?.let { (checkedAt, status) ->
                if (checkedAt.elapsedNow() < statusCacheTtl) return@withLock status
            }
            val fresh = probeStatus()
            cachedStatus = TimeSource.Monotonic.markNow() to fresh
            fresh
        }
    }

    private suspend fun probeStatus(): TailscaleStatus = withContext(Dispatchers.IO) {
        val cliStatus = readTailscaleJson()
        if (cliStatus != null) {
            return@withContext cliStatus
        }
        val connected = detectTailscaleInterface()
        TailscaleStatus(
            available = connected,
            localIp = findTailscaleIpv4(),
            setupState = when {
                connected -> TailscaleSetupState.CONNECTED
                !tailscaleInstalled() -> TailscaleSetupState.NOT_INSTALLED
                else -> TailscaleSetupState.UNKNOWN
            },
        )
    }

    actual suspend fun resolvePeer(hostId: String): String? = withContext(Dispatchers.IO) {
        val tailscaleStatus = status()
        if (!tailscaleStatus.available) return@withContext null

        tailscaleStatus.peers
            .filter { it.online }
            .firstOrNull { peer ->
                matchesTailscalePeer(peer, hostId)
            }?.tailscaleIp ?: run {
            if (isTailscaleAddress(hostId)) hostId else null
        }
    }

    private fun readTailscaleJson(): TailscaleStatus? {
        val output = listOf(
            listOf("tailscale", "status", "--json"),
            listOf("/Applications/Tailscale.app/Contents/MacOS/Tailscale", "status", "--json"),
        ).asSequence().mapNotNull { runCommand(*it.toTypedArray()) }.firstOrNull() ?: return null
        return parseTailscaleStatus(output)
    }

    private fun parseTailscaleStatus(json: String): TailscaleStatus? = runCatching {
        val root = Json.parseToJsonElement(json).jsonObject
        val self = root["Self"]?.jsonObject
        val localIp = self?.tailscaleAddress()
        val peers =
            root["Peer"]
                ?.jsonObject
                .orEmpty()
                .map { (peerId, element) ->
                    val peer = element.jsonObject
                    TailscalePeer(
                        id = peerId,
                        hostName = peer["HostName"]?.jsonPrimitive?.content.orEmpty(),
                        dnsName = peer["DNSName"]?.jsonPrimitive?.content,
                        tailscaleIp = peer.tailscaleAddress().orEmpty(),
                        online = peer["Online"]?.jsonPrimitive?.booleanOrNull ?: false,
                    )
                }.filter { it.tailscaleIp.isNotBlank() }

        val backendState = root["BackendState"]?.jsonPrimitive?.content
        val backendRunning = backendState?.let { it == "Running" } ?: detectTailscaleInterface()
        val connected = backendRunning && (localIp != null || detectTailscaleInterface())
        TailscaleStatus(
            available = connected,
            setupState = tailscaleSetupState(backendState, connected),
            localIp = localIp,
            peers = peers,
        )
    }.getOrNull()

    private fun JsonObject.tailscaleAddress(): String? {
        val ips = this["TailscaleIPs"]?.jsonArray ?: return null
        return chooseTailscaleAddress(ips.map { it.jsonPrimitive.content })
    }

    private fun detectTailscaleInterface(): Boolean = NetworkInterface.getNetworkInterfaces().toList().any { iface ->
        iface.isUp &&
            (
                iface.name.startsWith("tailscale") ||
                    iface.displayName?.contains("tailscale", true) == true ||
                    iface.inetAddresses.asSequence().mapNotNull { it.hostAddress }.any(::isTailscaleAddress)
                )
    }

    private fun findTailscaleIpv4(): String? = chooseTailscaleAddress(
        NetworkInterface
            .getNetworkInterfaces()
            .toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress },
    )

    private fun tailscaleInstalled(): Boolean {
        val executablePaths = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() }.map { File(it, "tailscale") }
        return executablePaths.any { it.isFile && it.canExecute() } ||
            File("/Applications/Tailscale.app").isDirectory ||
            File(System.getProperty("user.home"), "Applications/Tailscale.app").isDirectory ||
            listOf("/usr/bin/tailscale", "/usr/local/bin/tailscale", "/opt/homebrew/bin/tailscale").any { File(it).isFile }
    }

    private fun runCommand(vararg args: String): String? = runCatching {
        val process =
            ProcessBuilder(*args)
                .redirectErrorStream(true)
                .start()
        val output = ByteArrayOutputStream()
        val overflow = AtomicBoolean(false)
        val reader = thread(start = true, isDaemon = true) {
            runCatching {
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = process.inputStream.read(buffer)
                    if (count < 0) break
                    if (total < 1_000_000) {
                        val accepted = minOf(count, 1_000_000 - total)
                        output.write(buffer, 0, accepted)
                        total += accepted
                    }
                    if (total >= 1_000_000 && count > 0) {
                        overflow.set(true)
                    }
                }
            }
        }
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(500)
            return@runCatching null
        }
        reader.join(2_000)
        output.toByteArray().decodeToString().takeIf { process.exitValue() == 0 && !overflow.get() }
    }.getOrNull()
}
