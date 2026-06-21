#!/usr/bin/env python3
from pathlib import Path

p = Path(__file__).resolve().parents[1] / "shared/ui/src/commonMain/kotlin/com/luminaflex/ui/viewmodel/HomeViewModel.kt"
t = p.read_text()

if "RelayBootstrapClient" not in t:
    t = t.replace(
        "import com.luminaflex.connectivity.relay.RelayDeviceRegistry\n",
        "import com.luminaflex.connectivity.relay.RelayBootstrapClient\n"
        "import com.luminaflex.connectivity.relay.RelayDeviceRegistry\n"
        "import com.luminaflex.connectivity.relay.syncRelayBootstrap\n"
        "import com.luminaflex.connectivity.relay.isRelayDeviceId\n",
        1,
    )

if "relayBootstrapClient" not in t:
    t = t.replace(
        "    private val relayDeviceRegistry: RelayDeviceRegistry,\n",
        "    private val relayDeviceRegistry: RelayDeviceRegistry,\n"
        "    private val relayBootstrapClient: RelayBootstrapClient,\n",
        1,
    )

if "fun configureRelayUrl" not in t:
    insert = '''
    fun configureRelayUrl(url: String) = intent {
        val trimmed = url.trim().trimEnd('/')
        if (trimmed.isEmpty()) return@intent
        runCatching { syncRelayBootstrap(trimmed, relayBootstrapClient, configRepository) }
        reduce { state.copy(relayUrl = trimmed, error = null) }
        discoverHosts(showErrors = false)
    }

    fun connectToRelayWithSupportCode(code: String) = intent {
        val trimmed = code.trim()
        if (trimmed.length != 6) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter the 6-digit support code."))
            return@intent
        }
        val relayUrl = state.relayUrl ?: configRepository.getConfig().connectivity.relayUrl
        if (relayUrl.isNullOrBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("Set a relay URL in Settings first."))
            return@intent
        }
        try {
            val conn = relayDeviceRegistry.connectWithSupportCode(relayUrl, trimmed)
            configRepository.updateConfig { c ->
                c.copy(
                    viewer = c.viewer.copy(
                        lastConnectedHostId = conn.deviceId,
                        lastConnectedHostName = conn.deviceId,
                    ),
                )
            }
            postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
        } catch (e: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Invalid or expired code"))
        }
    }

    fun removeSavedHost(hostId: String) = intent {
        hostRepository.removeHost(hostId)
        credentialVault.remove(hostId)
        postSideEffect(HomeSideEffect.ShowMessage("Removed from My computers"))
    }

'''
    t = t.replace("    fun connectToRelayDevice(deviceId: String, password: String) = intent {", insert + "    fun connectToRelayDevice(deviceId: String, password: String) = intent {", 1)

# enrich connectToRelayDevice
old = """        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = trimmedId,
                    lastConnectedHostName = trimmedId,
                    relayConnectPassword = trimmedPassword,
                ),
            )
        }"""
new = """        val displayName = state.hosts.find { it.id == trimmedId }?.displayName
            ?: state.savedHosts.find { it.id == trimmedId }?.displayName
            ?: trimmedId
        credentialVault.saveRelayPassword(trimmedId, displayName, trimmedPassword)
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = trimmedId,
                    lastConnectedHostName = displayName,
                    relayConnectPassword = trimmedPassword,
                ),
            )
        }"""
if "credentialVault.saveRelayPassword" not in t:
    t = t.replace(old, new, 1)

# discoverHosts bootstrap
if "syncRelayBootstrap" not in t.split("fun discoverHosts")[1].split("fun ")[0]:
    t = t.replace(
        "        reduce { state.copy(isDiscovering = true, error = null, statusMessage = \"Looking for your computers…\") }\n        try {\n            val hosts = connectivity.discoverHosts()",
        "        reduce { state.copy(isDiscovering = true, error = null, statusMessage = \"Looking for your computers…\") }\n        try {\n            state.relayUrl?.let { url ->\n                runCatching { syncRelayBootstrap(url, relayBootstrapClient, configRepository) }\n            }\n            val hosts = connectivity.discoverHosts()",
        1,
    )

# ensureRelayDeviceRegistered pin
if "setDevicePinned" not in t:
    t = t.replace(
        "            startRelayHeartbeat(relayUrl, registration.deviceId, registration.token)\n        } catch (e: Exception) {",
        "            if (config.connectivity.pinMyComputerOnRelay) {\n"
        "                runCatching {\n"
        "                    relayDeviceRegistry.setDevicePinned(\n"
        "                        relayUrl,\n"
        "                        registration.deviceId,\n"
        "                        registration.token,\n"
        "                        pinned = true,\n"
        "                    )\n"
        "                }\n"
        "            }\n"
        "            startRelayHeartbeat(relayUrl, registration.deviceId, registration.token)\n"
        "        } catch (e: Exception) {",
        1,
    )

p.write_text(t)
print("HomeViewModel patched")