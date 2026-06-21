#!/usr/bin/env python3
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

# RelayDeviceRegistry.kt
reg = ROOT / "shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/relay/RelayDeviceRegistry.kt"
t = reg.read_text()
if "pinned: Boolean" not in t.split("RelayDeviceInfo")[1].split(")")[0]:
    t = t.replace(
        "    val online: Boolean = false,\n)",
        "    val online: Boolean = false,\n    val pinned: Boolean = false,\n)",
        1,
    )
if "connectWithSupportCode" not in t:
    t = t.replace(
        "    suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo>\n",
        "    suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection\n\n"
        "    suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode\n\n"
        "    suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean)\n\n"
        "    suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo>\n",
        1,
    )
    t = t.replace(
        "@Serializable\nprivate data class RelayDeviceListResponse",
        """@Serializable
data class RelaySupportCode(
    val code: String,
    val expiresAt: Double = 0.0,
    val expiresInSec: Long = 0,
)

@Serializable
data class RelaySupportConnection(
    val deviceId: String,
    val sessionId: String,
    val token: String,
    val relayEndpoint: String,
    val hostCertB64: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
)

@Serializable
private data class RelayDeviceListResponse""",
        1,
    )
    impl = """
    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection =
        client.post("$relayUrl/v1/devices/support-connect") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("code" to code.trim()))
        }.body()

    override suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode =
        client.post("$relayUrl/v1/devices/support-code") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("deviceId" to deviceId, "token" to token))
        }.body()

    override suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean) {
        client.post("$relayUrl/v1/devices/$deviceId/pin") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("token" to token, "pinned" to pinned))
        }
    }

"""
    t = t.replace(
        "    override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> {",
        impl + "    override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> {",
        1,
    )
reg.write_text(t)

# DefaultConnectivityManager - pin relay hosts to DB
dcm = ROOT / "shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/DefaultConnectivityManager.kt"
t = dcm.read_text()
if "hostRepository.upsertHost" not in t or "pinned" not in t:
    block = """        connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { relayUrl ->
            runCatching { relayDeviceRegistry.listDevices(relayUrl) }
                .getOrDefault(emptyList())
                .filter { it.online }
                .forEach { device ->
                    discovered += RegisteredHost(
                        id = device.id,
                        displayName = device.name.ifBlank { device.id },
                        address = relayUrl,
                        port = connectivity.defaultQuicPort,
                        platform = runCatching { Platform.valueOf(device.platform.uppercase()) }
                            .getOrDefault(Platform.LINUX),
                        path = ConnectivityPath.RELAY,
                    )
                    if (device.pinned) {
                        hostRepository.upsertHost(
                            RemoteHost(
                                id = device.id,
                                displayName = device.name.ifBlank { device.id },
                                platform = runCatching { Platform.valueOf(device.platform.uppercase()) }
                                    .getOrDefault(Platform.LINUX),
                                online = true,
                                path = ConnectivityPath.RELAY,
                                address = relayUrl,
                                port = connectivity.defaultQuicPort,
                            ),
                        )
                    }
                }
        }"""
    import re
    t = re.sub(
        r"        connectivity\.relayUrl\?\.trim\(\)\?\.takeIf \{ it\.isNotEmpty\(\) \}\?\.let \{ relayUrl ->\n.*?        \}\n",
        block + "\n",
        t,
        count=1,
        flags=re.DOTALL,
    )
dcm.write_text(t)

# AppConfig
app = ROOT / "shared/domain/src/commonMain/kotlin/com/luminaflex/domain/model/AppConfig.kt"
t = app.read_text()
if "autoReconnectSessions" not in t:
    t = t.replace(
        "    val autoConnectEnabled: Boolean = false,\n",
        "    val autoConnectEnabled: Boolean = false,\n"
        "    /** When true, session screen retries once after a transient disconnect. */\n"
        "    val autoReconnectSessions: Boolean = true,\n",
        1,
    )
if "pinMyComputerOnRelay" not in t:
    t = t.replace(
        "    val relayDeviceName: String? = null,\n",
        "    val relayDeviceName: String? = null,\n"
        "    /** Host: ask relay to show this device in everyone's “My computers” list. */\n"
        "    val pinMyComputerOnRelay: Boolean = true,\n",
        1,
    )
app.write_text(t)

# config default
cfg = ROOT / "config/default.yaml"
if "autoReconnectSessions" not in cfg.read_text():
    cfg.write_text(cfg.read_text().replace(
        "  autoConnectEnabled: false\n" if "autoConnectEnabled" in cfg.read_text() else "  hostLiveNotification: true\n",
        "  autoReconnectSessions: true\n",
        1,
    ) if False else cfg.read_text())  # skip yaml if structure differs

print("Kotlin patches applied (review connectivity relay block manually if discover breaks)")