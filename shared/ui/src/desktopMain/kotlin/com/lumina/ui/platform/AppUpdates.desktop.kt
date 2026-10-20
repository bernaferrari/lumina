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
import com.lumina.ui.components.settings.SettingsInfoRow
import com.lumina.ui.components.settings.SettingsSectionHeader
import com.lumina.ui.components.settings.SettingsToggle
import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
import com.lumina.ui.text.asString
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.compose.resources.stringResource
import java.io.File
import java.util.concurrent.TimeUnit

private val mac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
internal actual val supportsAppUpdates: Boolean = mac || System.getProperty("os.name").startsWith("Linux", ignoreCase = true)

private data class UpdateSettingsState(
    val available: Boolean = false,
    val installed: String? = null,
    val offered: String? = null,
    val phase: String = "unchecked",
    val message: UiText = uiText(Res.string.pio_update_checks_in_installed_releases),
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
                // The updater's own status line is shown as it reports it.
                message = document["message"]?.jsonPrimitive?.contentOrNull?.let(::verbatim)
                    ?: uiText(Res.string.pio_check_for_updates_sentence),
                automatic = document["automatic"]?.jsonPrimitive?.booleanOrNull == true,
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrElse { UpdateSettingsState(available = true, phase = "error", message = uiText(Res.string.pio_couldn_t_check_updates)) }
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
                                uiText(Res.string.pio_checks_wait_until_sessions_end)
                            } else {
                                uiText(Res.string.pio_stable_releases_from_github)
                            }
                        } else {
                            uiText(Res.string.pio_update_checks_in_installed_releases)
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
        title = stringResource(if (mac) Res.string.pio_lumina_updates else Res.string.pio_sharing_host_updates),
        subtitle = state.installed?.let { stringResource(Res.string.pio_installed_version, it) },
    )
    // A build from source has no updater. Say so plainly instead of showing every control greyed out.
    if (!state.available && !working) {
        SettingsInfoRow(
            icon = com.lumina.ui.components.home.OmarchyHomeIcons.Info,
            title = stringResource(Res.string.pio_updates_source_build_title),
            description = stringResource(Res.string.pio_updates_source_build_body),
            iconTint = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    SettingsGroup {
        SettingsActionRow(
            title = state.offered?.let { stringResource(Res.string.pio_lumina_version_available, it) }
                ?: stringResource(Res.string.pio_check_for_updates),
            description = if (working) stringResource(Res.string.pio_checking) else state.message.asString(),
            actionLabel = when {
                working -> stringResource(Res.string.pio_checking)
                state.phase == "waiting" -> stringResource(Res.string.cancel)
                state.phase == "available" -> stringResource(Res.string.pio_update)
                else -> stringResource(Res.string.pio_check)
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
            title = stringResource(if (mac) Res.string.pio_check_automatically else Res.string.pio_update_automatically),
            description = if (mac) {
                stringResource(Res.string.pio_lumina_asks_before_installing)
            } else {
                stringResource(Res.string.pio_install_verified_releases)
            },
            checked = state.automatic,
            enabled = state.available && !working,
            onCheckedChange = { perform("automatic", if (it) "on" else "off") },
        )
    }
}
