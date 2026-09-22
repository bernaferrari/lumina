package com.luminaflex.ui.components

import com.luminaflex.connectivity.util.parseProtocolComputerAddress

internal object MachineEditorValidation {
    fun port(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1..65535 }

    fun canSaveRdp(
        host: String,
        username: String,
        portText: String,
        sshEnabled: Boolean,
        sshHost: String,
        sshUsername: String,
        sshPortText: String,
    ): Boolean = parseProtocolComputerAddress(host, "rdp", port(portText) ?: 3389) != null &&
        username.isNotBlank() &&
        port(portText) != null &&
        (!sshEnabled || (sshHost.isNotBlank() && sshUsername.isNotBlank() && port(sshPortText) != null))

    fun canSaveVnc(
        host: String,
        portText: String,
        sshEnabled: Boolean,
        sshHost: String,
        sshUsername: String,
        sshPortText: String,
    ): Boolean = parseProtocolComputerAddress(host, "vnc", port(portText) ?: 5900) != null &&
        port(portText) != null &&
        (!sshEnabled || (sshHost.isNotBlank() && sshUsername.isNotBlank() && port(sshPortText) != null))
}
