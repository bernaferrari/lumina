package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.lumina.ui.components.settings.SettingsActionRow
import com.lumina.ui.components.settings.SettingsGroup
import com.lumina.ui.components.settings.SettingsSectionHeader
import com.lumina.ui.components.settings.SettingsToggle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit

private val mac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
internal actual val supportsAppUpdates: Boolean = mac || System.getProperty("os.name").startsWith("Linux", ignoreCase = true)

private data class UpdateSettingsState(
    val available: Boolean = false,
    val installed: String? = null,
    val offered: String? = null,
    val phase: String = "unchecked",
    val message: String = "Update checks are available in installed releases.",
    val automatic: Boolean = false,
)

private fun linuxUpdate(command: String, value: String? = null): UpdateSettingsState {
    val executable = File(System.getProperty("user.home"), ".local/bin/lumina-update")
    if (!executable.canExecute()) return UpdateSettingsState()
    return runCatching {
        val args = listOfNotNull(executable.absolutePath, command, value)
        val process = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            check(process.waitFor(if (command == "apply") 180 else 90, TimeUnit.SECONDS)) { "Update check timed out" }
            val document = Json.parseToJsonElement(process.inputStream.bufferedReader().readText()).jsonObject
            UpdateSettingsState(
                available = true,
                installed = document["installed"]?.jsonPrimitive?.contentOrNull,
                offered = document["available"]?.jsonPrimitive?.contentOrNull,
                phase = document["state"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                message = document["message"]?.jsonPrimitive?.contentOrNull ?: "Check for updates.",
                automatic = document["automatic"]?.jsonPrimitive?.booleanOrNull == true,
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrElse { UpdateSettingsState(available = true, phase = "error", message = "Couldn’t check updates. Try again.") }
}

@Composable
internal actual fun PlatformUpdateSettings() {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    val activityBusy by desktopUpdateActivity.busy.collectAsState()
    val state by produceState(UpdateSettingsState(), refresh, activityBusy) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                if (mac) {
                    UpdateSettingsState(
                        available = MacAppUpdater.available,
                        installed = if (MacAppUpdater.available) MacAppUpdater.version else null,
                        automatic = MacAppUpdater.automatic,
                        message = if (MacAppUpdater.available) {
                            if (activityBusy) {
                                "Checks wait until your connections and sharing have ended."
                            } else {
                                "Stable releases from GitHub."
                            }
                        } else {
                            "Update checks are available in installed releases."
                        },
                    )
                } else {
                    linuxUpdate("status")
                }
            }
            delay(2_000)
        }
    }
    fun perform(command: String, option: String? = null) {
        if (working) return
        working = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (mac) {
                        if (command == "automatic") MacAppUpdater.setAutomatic(option == "on") else MacAppUpdater.check()
                    } else {
                        linuxUpdate(command, option)
                    }
                }
            } finally {
                working = false
                refresh++
            }
        }
    }

    SettingsSectionHeader(
        title = if (mac) "Lumina updates" else "Sharing host updates",
        subtitle = state.installed?.let { "Installed version $it" },
    )
    SettingsGroup {
        SettingsActionRow(
            title = state.offered?.let { "Lumina $it is available" } ?: "Check for updates",
            description = if (working) "Checking…" else state.message,
            actionLabel = when {
                working -> "Checking…"
                state.phase == "waiting" -> "Cancel"
                state.phase == "available" -> "Update"
                else -> "Check"
            },
            enabled = state.available && !working && (!mac || !activityBusy),
            onClick = {
                perform(
                    when (state.phase) {
                        "available", "downloaded" -> "apply"
                        "waiting" -> "cancel"
                        else -> "check"
                    },
                )
            },
        )
        SettingsToggle(
            title = if (mac) "Check automatically" else "Update automatically",
            description = if (mac) {
                "Lumina asks before installing. Your connections are never interrupted."
            } else {
                "Install verified releases when no device is connected. Pairing is kept."
            },
            checked = state.automatic,
            enabled = state.available && !working,
            onCheckedChange = { perform("automatic", if (it) "on" else "off") },
        )
    }
}
