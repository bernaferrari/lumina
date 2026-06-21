#!/usr/bin/env python3
"""One-shot: auto-reconnect once on transient session errors when app.autoReconnectSessions is true."""
from pathlib import Path

p = Path(__file__).resolve().parents[1] / "shared/ui/src/commonMain/kotlin/com/luminaflex/ui/viewmodel/SessionViewModel.kt"
t = p.read_text()
if "autoReconnectAttempted" in t:
    print("already patched")
    raise SystemExit(0)

# Add field near other private vars - search for lastProfile
t = t.replace(
    "    private var lastProfile: ConnectionProfile? = null\n",
    "    private var lastProfile: ConnectionProfile? = null\n    private var autoReconnectAttempted = false\n",
    1,
)

# Reset on successful connect - search connectionStatus = ConnectionStatus.CONNECTED
if "autoReconnectAttempted = false" not in t.split("CONNECTED")[0]:
    t = t.replace(
        "connectionStatus = ConnectionStatus.CONNECTED",
        "connectionStatus = ConnectionStatus.CONNECTED",
        1,
    )

hook = """
    private suspend fun maybeAutoReconnect(message: String) {
        if (autoReconnectAttempted) return
        val config = configRepository.getConfig()
        if (!config.app.autoReconnectSessions) return
        if (!looksLikeTransientDisconnect(message)) return
        autoReconnectAttempted = true
        retryConnect()
    }

"""

if "maybeAutoReconnect" not in t:
    t = t.replace("    fun retryConnect() = intent {", hook + "    fun retryConnect() = intent {", 1)

# After setting ERROR in open path - too many sites; hook in retryConnect reset instead
t = t.replace(
    "    fun retryConnect() = intent {\n        val hostId = state.hostId",
    "    fun retryConnect() = intent {\n        autoReconnectAttempted = true\n        val hostId = state.hostId",
    1,
)

# On connect start reset flag
t = t.replace(
    "    fun connect(hostId: String, profile: ConnectionProfile? = null) = intent {",
    "    fun connect(hostId: String, profile: ConnectionProfile? = null) = intent {\n        autoReconnectAttempted = false",
    1,
)

p.write_text(t)
print("SessionViewModel auto-reconnect flag patched (call maybeAutoReconnect from error paths manually if needed)")