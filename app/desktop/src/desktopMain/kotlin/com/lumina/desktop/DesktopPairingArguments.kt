package com.lumina.desktop

import com.lumina.domain.model.LuminaConfig
import java.io.File
import java.util.UUID

/** Endpoint grants are enrolled by the host; relay credentials authorize routing only. */
internal fun desktopPairingArguments(runtime: File, address: String, output: File, config: LuminaConfig): List<String> = buildList {
    val relayId = config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
    require(relayId == null || (relayId.length == 9 && relayId.all { it in '0'..'9' })) {
        "Register this computer for remote connections before creating its invitation."
    }
    addAll(
        listOf(
            "--identity-dir", File(runtime, "identity").path,
            "--trust-store", File(runtime, "identity/device-trust.json").path,
            "--require-pairing",
            "--pairing-device-id", "viewer-${UUID.randomUUID()}",
            "--advertise-address", address,
            "--export-pairing", output.absolutePath,
        ),
    )
    if (relayId != null) {
        addAll(listOf("--relay-device-id", relayId))
        config.connectivity.relayUrl?.takeIf { it.isNotBlank() }?.let { addAll(listOf("--relay", it)) }
        config.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }?.let {
            addAll(listOf("--relay-routing-password-file", File(runtime, "relay-routing-password").path))
        }
    }
    if (config.features.hostAllowAppLaunch) add("--allow-app-launch")
    if (config.features.hostAllowTheme) add("--allow-theme")
    if (config.features.hostAllowSystem) add("--allow-system")
}
