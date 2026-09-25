package com.lumina.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.home.HomeConnectValidation
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HostOnboardingSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onPrepareSharing: () -> Unit = {},
    onStartSharing: suspend () -> Result<Unit>,
    onSharingStarted: () -> Unit = onDismiss,
    relayUrl: String? = null,
    relayDeviceId: String? = null,
    relayDevicePassword: String? = null,
    isRegisteringRelay: Boolean = false,
    remoteControlHint: String? = null,
    onOpenRemoteControlSettings: (() -> Unit)? = null,
    remoteControlPermissionSatisfied: Boolean = true,
    relayUrlDraft: String = "",
    onRelayUrlDraftChange: ((String) -> Unit)? = null,
    onApplyRelayUrl: (suspend (String) -> Result<Unit>)? = null,
    requirePinSet: Boolean = false,
    hasPinSet: Boolean = false,
    onSetPinRequested: (() -> Unit)? = null,
) {
    if (!visible) return
    var currentStep by remember { mutableStateOf<HostOnboardingStep?>(null) }
    var relayApplyBusy by remember { mutableStateOf(false) }
    var relayApplyError by remember { mutableStateOf<String?>(null) }
    var startBusy by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val permissionStep = hostOnboardingPermissionStep()
    val needsRelayUrl = relayUrl.isNullOrBlank() && onApplyRelayUrl != null && onRelayUrlDraftChange != null
    val needsPin = requirePinSet && !hasPinSet
    val steps =
        HostOnboardingPolicy.steps(
            needsRelayUrl = needsRelayUrl,
            hasRelay = !relayUrl.isNullOrBlank(),
            needsPin = needsPin,
            needsPermissions = permissionStep != null || !remoteControlHint.isNullOrBlank(),
        )
    val step = HostOnboardingPolicy.resolve(currentStep ?: steps.first(), steps)
    val stepIndex = steps.indexOf(step).coerceAtLeast(0)
    val progress = (stepIndex + 1).toFloat() / steps.size.toFloat()
    fun submitRelay(normalizedRelay: String) {
        val applyRelay = onApplyRelayUrl ?: return
        scope.launch {
            relayApplyBusy = true
            relayApplyError = null
            applyRelay(normalizedRelay).fold(
                // Applying the URL removes RelayUrlSetup from the dynamic list.
                // Advance by step identity so that recomposition cannot skip Relay.
                onSuccess = { currentStep = HostOnboardingStep.Relay },
                onFailure = { relayApplyError = it.message ?: "Couldn't connect to this relay." },
            )
            relayApplyBusy = false
        }
    }

    LaunchedEffect(visible) {
        if (visible) {
            currentStep = steps.first()
            relayApplyBusy = false
            relayApplyError = null
            startBusy = false
            startError = null
            onPrepareSharing()
        }
    }
    LaunchedEffect(hasPinSet) {
        if (hasPinSet && currentStep == HostOnboardingStep.PinSetup) {
            currentStep = HostOnboardingPolicy.nextAfter(HostOnboardingStep.PinSetup, steps)
        }
    }

    LaunchedEffect(steps, currentStep) {
        val resolved = HostOnboardingPolicy.resolve(currentStep ?: steps.first(), steps)
        if (resolved != currentStep) currentStep = resolved
    }

    ModalBottomSheet(
        shape = RoundedCornerShape(4.dp),
        tonalElevation = 0.dp,
        dragHandle = null,
        onDismissRequest = { if (!relayApplyBusy && !startBusy) onDismiss() },
    ) {
        Box(
            modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier =
                Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OmarchyTextButton(onClick = onDismiss, enabled = !relayApplyBusy && !startBusy) { Text("Close") }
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
                        val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft)
                        val relayIsInvalid = relayUrlDraft.isNotBlank() && normalizedRelay == null
                        val focusManager = LocalFocusManager.current
                        Text(stringResource(Res.string.onb_relay_title), style = MaterialTheme.typography.headlineSmall)
                        Text(
                            text = stringResource(Res.string.onb_relay_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
                            TextField(
                                value = relayUrlDraft,
                                onValueChange = onRelayUrlDraftChange,
                                modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(64.dp),
                                label = { Text("Relay address") },
                                placeholder = { Text("https://relay.example.com") },
                                singleLine = true,
                                isError = relayIsInvalid,
                                keyboardOptions =
                                KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions =
                                KeyboardActions(
                                    onDone = {
                                        if (normalizedRelay != null) {
                                            focusManager.clearFocus()
                                            submitRelay(normalizedRelay)
                                        }
                                    },
                                ),
                                shape = MaterialTheme.shapes.large,
                                colors =
                                TextFieldDefaults.colors(
                                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                                    disabledIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                                ),
                            )
                            Box(modifier = Modifier.height(20.dp)) {
                                val fieldError = if (relayIsInvalid) "Enter an http:// or https:// address." else relayApplyError
                                if (fieldError != null) {
                                    Text(
                                        text = fieldError,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                    HostOnboardingStep.PinSetup -> {
                        Text(stringResource(Res.string.onb_pin_title), style = MaterialTheme.typography.headlineSmall)
                        Text(
                            text = stringResource(Res.string.onb_pin_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HostOnboardingStep.Relay ->
                        RelayStepContent(
                            relayDeviceId = relayDeviceId,
                            relayDevicePassword = relayDevicePassword,
                            isRegisteringRelay = isRegisteringRelay,
                        )
                    HostOnboardingStep.Permissions ->
                        PermissionStepContent(
                            step = permissionStep,
                            remoteControlHint = remoteControlHint,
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
                        Box(modifier = Modifier.height(20.dp)) {
                            startError?.let { message ->
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (stepIndex > 0) {
                        OmarchyTextButton(
                            onClick = { currentStep = HostOnboardingPolicy.previousBefore(step, steps) },
                            enabled = !relayApplyBusy && !startBusy && !isRegisteringRelay,
                        ) {
                            Text(stringResource(Res.string.back))
                        }
                    }
                    if (step != HostOnboardingStep.Ready) {
                        val continueEnabled =
                            HostOnboardingPolicy.continueEnabled(
                                step = step,
                                relayBusy = isRegisteringRelay || relayApplyBusy,
                                relayDeviceId = relayDeviceId,
                                relayUrlValid = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft) != null,
                                canSetPin = onSetPinRequested != null,
                                permissionSatisfied = remoteControlPermissionSatisfied,
                                canRequestPermission = onOpenRemoteControlSettings != null,
                            )
                        OmarchyButton(
                            onClick = {
                                when (step) {
                                    HostOnboardingStep.RelayUrlSetup -> {
                                        val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft)
                                        if (normalizedRelay != null) submitRelay(normalizedRelay)
                                    }
                                    HostOnboardingStep.PinSetup -> onSetPinRequested?.invoke()
                                    HostOnboardingStep.Relay -> {
                                        if (!relayDeviceId.isNullOrBlank()) {
                                            writeClipboardText(connectionDetails(relayDeviceId, relayDevicePassword))
                                            currentStep = HostOnboardingPolicy.nextAfter(step, steps)
                                        }
                                    }
                                    HostOnboardingStep.Permissions -> {
                                        if (remoteControlPermissionSatisfied) {
                                            currentStep = HostOnboardingPolicy.nextAfter(step, steps)
                                        } else {
                                            onOpenRemoteControlSettings?.invoke()
                                        }
                                    }
                                    HostOnboardingStep.Ready -> Unit
                                }
                            },
                            enabled = continueEnabled,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                when (step) {
                                    HostOnboardingStep.PinSetup -> stringResource(Res.string.settings_set_pin)
                                    HostOnboardingStep.Relay -> "Copy details and continue"
                                    HostOnboardingStep.Permissions ->
                                        permissionStep?.actionLabel
                                            ?: if (onOpenRemoteControlSettings != null) {
                                                stringResource(Res.string.onb_open_accessibility)
                                            } else {
                                                stringResource(Res.string.continue_label)
                                            }
                                    HostOnboardingStep.RelayUrlSetup,
                                    HostOnboardingStep.Ready,
                                    -> stringResource(Res.string.continue_label)
                                },
                            )
                        }
                    } else {
                        OmarchyButton(
                            onClick = {
                                scope.launch {
                                    startBusy = true
                                    startError = null
                                    onStartSharing().fold(
                                        onSuccess = { onSharingStarted() },
                                        onFailure = { startError = it.message ?: "Couldn't start sharing." },
                                    )
                                    startBusy = false
                                }
                            },
                            enabled = !isRegisteringRelay && !startBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            if (startBusy) {
                                LuminaLoadingIndicator(size = 20.dp)
                            } else {
                                Text(stringResource(Res.string.onb_start_sharing))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RelayStepContent(relayDeviceId: String?, relayDevicePassword: String?, isRegisteringRelay: Boolean) {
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
                fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!relayDevicePassword.isNullOrBlank()) {
                Text(
                    text = "Password: $relayDevicePassword",
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
private fun PermissionStepContent(step: HostOnboardingPermissionStep?, remoteControlHint: String?) {
    Text(step?.title ?: "Device permissions", style = MaterialTheme.typography.headlineSmall)
    Text(
        text = listOfNotNull(step?.body, remoteControlHint).distinct().joinToString("\n\n"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun connectionDetails(deviceId: String, password: String?): String = buildString {
    append("Device ID: ")
    append(deviceId)
    if (!password.isNullOrBlank()) {
        append("\nPassword: ")
        append(password)
    }
}
