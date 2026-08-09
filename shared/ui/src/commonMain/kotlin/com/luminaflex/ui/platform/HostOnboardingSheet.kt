package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.LuminaRelayUrlCard
import com.luminaflex.ui.res.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HostOnboardingSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onPrepareSharing: () -> Unit = {},
    onStartSharing: () -> Unit,
    relayUrl: String? = null,
    relayDeviceId: String? = null,
    relayDevicePassword: String? = null,
    isRegisteringRelay: Boolean = false,
    onCopied: (String) -> Unit = {},
    remoteControlHint: String? = null,
    onOpenRemoteControlSettings: (() -> Unit)? = null,
    relayUrlDraft: String = "",
    onRelayUrlDraftChange: ((String) -> Unit)? = null,
    onApplyRelayUrl: (() -> Unit)? = null,
    requirePinSet: Boolean = false,
    hasPinSet: Boolean = false,
    onSetPinRequested: (() -> Unit)? = null,
    onCreateSupportCode: (suspend () -> String?)? = null,
    onRotatePassword: (suspend () -> String?)? = null,
) {
    if (!visible) return
    val sheetState = rememberModalBottomSheetState()
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var stepIndex by remember { mutableIntStateOf(0) }

    val permissionStep = hostOnboardingPermissionStep()
    val needsRelayUrl = relayUrl.isNullOrBlank() && onApplyRelayUrl != null && onRelayUrlDraftChange != null
    val steps =
        remember(relayUrl, permissionStep, remoteControlHint, needsRelayUrl, requirePinSet, hasPinSet) {
            buildList {
                add(HostOnboardingStep.Welcome)
                if (needsRelayUrl) add(HostOnboardingStep.RelayUrlSetup)
                if (!relayUrl.isNullOrBlank()) add(HostOnboardingStep.Relay)
                if (requirePinSet && !hasPinSet) add(HostOnboardingStep.PinSetup)
                add(HostOnboardingStep.Trust)
                permissionStep?.let { add(HostOnboardingStep.Permissions) }
                if (!remoteControlHint.isNullOrBlank()) add(HostOnboardingStep.RemoteControl)
                add(HostOnboardingStep.Ready)
            }
        }
    val step = steps[stepIndex.coerceIn(steps.indices)]
    val progress = (stepIndex + 1).toFloat() / steps.size.toFloat()
    val scope = rememberCoroutineScope()
    var supportCode by remember { mutableStateOf<String?>(null) }
    var supportCodeBusy by remember { mutableStateOf(false) }
    var rotateBusy by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (visible) {
            stepIndex = 0
            fingerprint = readHostCertFingerprint()
            onPrepareSharing()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(Res.string.onb_step_of, stepIndex + 1, steps.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (step) {
                HostOnboardingStep.RelayUrlSetup -> {
                    Text(stringResource(Res.string.onb_relay_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = stringResource(Res.string.onb_relay_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
                        LuminaRelayUrlCard(
                            relayUrlDraft = relayUrlDraft,
                            onRelayUrlDraftChange = onRelayUrlDraftChange,
                            onApply = onApplyRelayUrl,
                            title = "",
                            description = "",
                        )
                    }
                }
                HostOnboardingStep.PinSetup -> {
                    Text(stringResource(Res.string.onb_pin_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = stringResource(Res.string.onb_pin_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onSetPinRequested != null) {
                        FilledTonalButton(
                            onClick = onSetPinRequested,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (hasPinSet) {
                                    stringResource(
                                        Res.string.onb_pin_set_continue,
                                    )
                                } else {
                                    stringResource(Res.string.settings_set_pin)
                                },
                            )
                        }
                    }
                }
                HostOnboardingStep.Welcome -> {
                    Text(stringResource(Res.string.onb_welcome_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text =
                        "In a minute you'll be ready for others to connect to ${hostOnboardingDeviceLabel()}. " +
                            "We'll set up remote access, a trust certificate, and optional PIN protection.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HostOnboardingStep.Relay ->
                    RelayStepContent(
                        relayDeviceId = relayDeviceId,
                        relayDevicePassword = relayDevicePassword,
                        isRegisteringRelay = isRegisteringRelay,
                        onCopied = onCopied,
                        supportCode = supportCode,
                        supportCodeBusy = supportCodeBusy,
                        onCreateSupportCode =
                        if (onCreateSupportCode != null) {
                            {
                                supportCodeBusy = true
                                scope.launch {
                                    supportCode = onCreateSupportCode.invoke()
                                    supportCodeBusy = false
                                    supportCode?.let {
                                        writeClipboardText(it)
                                        onCopied("Support code copied")
                                    }
                                }
                            }
                        } else {
                            null
                        },
                        onRotatePassword =
                        if (onRotatePassword != null) {
                            {
                                rotateBusy = true
                                scope.launch {
                                    val newPassword = onRotatePassword.invoke()
                                    rotateBusy = false
                                    newPassword?.let {
                                        writeClipboardText(it)
                                        onCopied("Password rotated — new password copied: $it")
                                    }
                                }
                            }
                        } else {
                            null
                        },
                        rotateBusy = rotateBusy,
                    )
                HostOnboardingStep.Trust -> TrustStepContent(fingerprint = fingerprint)
                HostOnboardingStep.Permissions ->
                    permissionStep?.let {
                        PermissionStepContent(
                            step = it,
                            onAction = onOpenRemoteControlSettings,
                        )
                    }
                HostOnboardingStep.RemoteControl ->
                    RemoteControlStepContent(
                        hint = remoteControlHint.orEmpty(),
                        onOpenSettings = onOpenRemoteControlSettings,
                    )
                HostOnboardingStep.Ready -> {
                    Text(stringResource(Res.string.onb_ready_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text =
                        "Start sharing when you're ready. Viewers can find this device on your network" +
                            if (!relayUrl.isNullOrBlank() && !relayDeviceId.isNullOrBlank()) {
                                " or connect with your 9-digit ID and password."
                            } else {
                                "."
                            } + " You can stop sharing anytime from the home screen.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (stepIndex > 0) {
                    OutlinedButton(onClick = { stepIndex -= 1 }) {
                        Text(stringResource(Res.string.back))
                    }
                }
                if (step != HostOnboardingStep.Ready) {
                    val continueEnabled =
                        when (step) {
                            HostOnboardingStep.Relay -> !isRegisteringRelay
                            HostOnboardingStep.RelayUrlSetup -> !relayUrl.isNullOrBlank()
                            HostOnboardingStep.PinSetup -> hasPinSet
                            else -> true
                        }
                    Button(
                        onClick = { stepIndex += 1 },
                        enabled = continueEnabled,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(Res.string.continue_label))
                    }
                } else {
                    Button(
                        onClick = {
                            onStartSharing()
                            onDismiss()
                        },
                        enabled = !isRegisteringRelay,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(Res.string.onb_start_sharing))
                    }
                }
            }
        }
    }
}

private enum class HostOnboardingStep {
    Welcome,
    RelayUrlSetup,
    Relay,
    PinSetup,
    Trust,
    Permissions,
    RemoteControl,
    Ready,
}

@Composable
private fun RelayStepContent(
    relayDeviceId: String?,
    relayDevicePassword: String?,
    isRegisteringRelay: Boolean,
    onCopied: (String) -> Unit,
    supportCode: String? = null,
    supportCodeBusy: Boolean = false,
    onCreateSupportCode: (() -> Unit)? = null,
    onRotatePassword: (() -> Unit)? = null,
    rotateBusy: Boolean = false,
) {
    Text(stringResource(Res.string.settings_anywhere), style = MaterialTheme.typography.headlineSmall)
    Text(
        text = stringResource(Res.string.onb_relay_share_body),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    when {
        isRegisteringRelay -> {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LuminaLoadingIndicator(size = 24.dp)
                Text(stringResource(Res.string.onb_registering), style = MaterialTheme.typography.bodyMedium)
            }
        }
        !relayDeviceId.isNullOrBlank() -> {
            Text(
                text = relayDeviceId,
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!relayDevicePassword.isNullOrBlank()) {
                Text(
                    text = "Password: $relayDevicePassword",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            supportCode?.let { code ->
                Text(
                    text = "One-time help code: $code",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (onCreateSupportCode != null) {
                FilledTonalButton(
                    onClick = onCreateSupportCode,
                    enabled = !supportCodeBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (supportCodeBusy) {
                        LuminaLoadingIndicator(size = 20.dp)
                    } else {
                        Text(stringResource(Res.string.onb_create_help_code))
                    }
                }
            }
            if (onRotatePassword != null) {
                FilledTonalButton(
                    onClick = onRotatePassword,
                    enabled = !rotateBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (rotateBusy) {
                        LuminaLoadingIndicator(size = 20.dp)
                    } else {
                        Text("Rotate password")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        writeClipboardText(relayDeviceId)
                        onCopied("Device ID copied")
                    },
                ) {
                    Text(stringResource(Res.string.onb_copy_id))
                }
                if (!relayDevicePassword.isNullOrBlank()) {
                    FilledTonalButton(
                        onClick = {
                            writeClipboardText(relayDevicePassword)
                            onCopied("Password copied")
                        },
                    ) {
                        Text(stringResource(Res.string.onb_copy_password))
                    }
                }
            }
        }
        else -> {
            Text(
                text = "Setting up relay registration…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TrustStepContent(fingerprint: String?) {
    Text(stringResource(Res.string.onb_trust_title), style = MaterialTheme.typography.headlineSmall)
    Text(
        text = stringResource(Res.string.onb_trust_body),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    fingerprint?.let { fp ->
        Text(
            text = fp,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Text(
        text = "Certificate: ${resolveHostCertPath("host-cert.der")}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PermissionStepContent(step: HostOnboardingPermissionStep, onAction: (() -> Unit)?) {
    Text(step.title, style = MaterialTheme.typography.headlineSmall)
    Text(
        text = step.body,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (onAction != null && !step.actionLabel.isNullOrBlank()) {
        FilledTonalButton(
            onClick = onAction,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(step.actionLabel)
        }
    }
}

@Composable
private fun RemoteControlStepContent(hint: String, onOpenSettings: (() -> Unit)?) {
    Text(stringResource(Res.string.onb_remote_title), style = MaterialTheme.typography.headlineSmall)
    Text(
        text = hint,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (onOpenSettings != null) {
        FilledTonalButton(
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(Res.string.onb_open_accessibility))
        }
    }
}
