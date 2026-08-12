package com.luminaflex.ui.components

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
    ): Boolean = host.isNotBlank() &&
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
    ): Boolean = host.isNotBlank() &&
        port(portText) != null &&
        (!sshEnabled || (sshHost.isNotBlank() && sshUsername.isNotBlank() && port(sshPortText) != null))
}
