package com.lumina.ui.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.OmarchyButton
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
    readyOptions: @Composable () -> Unit = {},
) {
    val l10nCouldnTReachThat = stringResource(Res.string.platform_couldn_t_reach_that_connection_server)
    val l10nCouldnTStartSharing = stringResource(Res.string.platform_couldn_t_start_sharing)
    val l10nEnterAnHttpOr = stringResource(Res.string.platform_enter_an_http_or_https_address)
    val l10nYouCanRevokeAccess = stringResource(Res.string.platform_you_can_revoke_access_or_stop)
    if (!visible) return
    var currentStep by remember { mutableStateOf<HostOnboardingStep?>(null) }
    var relayApplyBusy by remember { mutableStateOf(false) }
    var relayApplyError by remember { mutableStateOf<String?>(null) }
    var relaySetupSkipped by remember { mutableStateOf(false) }
    var startBusy by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val permissionStep = hostOnboardingPermissionStep()
    val needsRelayUrl = !relaySetupSkipped && relayUrl.isNullOrBlank() && onApplyRelayUrl != null && onRelayUrlDraftChange != null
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
                onFailure = { relayApplyError = it.message ?: l10nCouldnTReachThat },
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

    val locked = relayApplyBusy || startBusy
    LuminaConnectionDialog(
        title = stringResource(Res.string.ui_share_this_computer_9c11f3),
        onDismiss = { if (!locked) onDismiss() },
        onBack = if (stepIndex > 0 && !locked && !isRegisteringRelay) {
            { currentStep = HostOnboardingPolicy.previousBefore(step, steps) }
        } else {
            null
        },
        busy = locked,
        scrollKey = step,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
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
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            when (step) {
                                HostOnboardingStep.PinSetup -> stringResource(Res.string.settings_set_pin)
                                HostOnboardingStep.Relay -> stringResource(Res.string.continue_label)
                                HostOnboardingStep.Permissions -> when {
                                    remoteControlPermissionSatisfied -> stringResource(Res.string.continue_label)
                                    permissionStep?.actionLabel != null -> stringResource(permissionStep.actionLabel)
                                    onOpenRemoteControlSettings != null ->
                                            stringResource(Res.string.onb_open_accessibility)
                                    else -> stringResource(Res.string.continue_label)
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
                                    onFailure = { startError = it.message ?: l10nCouldnTStartSharing },
                                )
                                startBusy = false
                            }
                        },
                        enabled = !isRegisteringRelay && !startBusy,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        if (startBusy) {
                            LuminaLoadingIndicator(size = 20.dp)
                        } else {
                            Text(stringResource(Res.string.onb_start_sharing))
                        }
                    }
                }
            }
        },
    ) {
        StepMeter(index = stepIndex, count = steps.size)
        when (step) {
            HostOnboardingStep.RelayUrlSetup -> {
                val normalizedRelay = HomeConnectValidation.normalizeRelayUrl(relayUrlDraft)
                val relayIsInvalid = relayUrlDraft.isNotBlank() && normalizedRelay == null
                val focusManager = LocalFocusManager.current
                Text(stringResource(Res.string.onb_relay_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = stringResource(Res.string.onb_relay_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
                    val fieldError = if (relayIsInvalid) l10nEnterAnHttpOr else relayApplyError
                    ConnectionFormField(
                        autoFocus = true,
                        value = relayUrlDraft,
                        onValueChange = onRelayUrlDraftChange,
                        label = stringResource(Res.string.ui_connection_server_d15504),
                        placeholder = { Text(stringResource(Res.string.settings_relay_placeholder)) },
                        isError = fieldError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                        onSubmit = {
                            if (normalizedRelay != null) {
                                focusManager.clearFocus()
                                submitRelay(normalizedRelay)
                            }
                        },
                        supportingText = fieldError?.let { { FormFieldHint(it, isError = true) } },
                    )
                }
                TextButton(
                    onClick = {
                        focusManager.clearFocus()
                        relaySetupSkipped = true
                    },
                    enabled = !relayApplyBusy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(Res.string.onb_use_local_network))
                }
            }
            HostOnboardingStep.PinSetup -> {
                Text(stringResource(Res.string.onb_pin_title), style = MaterialTheme.typography.titleMedium)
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
                Text(stringResource(Res.string.onb_ready_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    text =
                    stringResource(Res.string.ui_start_sharing_then_copy_a_private_invitation_for_86bb10) +
                        l10nYouCanRevokeAccess,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                readyOptions()
                Box(modifier = Modifier.heightIn(min = 20.dp)) {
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
    }
}

/** Omarchy-style segmented progress: one bar per step, filled up to the current one. */
@Composable
private fun StepMeter(index: Int, count: Int) {
    if (count < 2) return
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { step ->
            Box(
                Modifier
                    .weight(1f)
                    .height(3.dp)
                    .background(
                        if (step <= index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    ),
            )
        }
        Text(
            text = stringResource(Res.string.onb_step_of, index + 1, count),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

@Composable
private fun RelayStepContent(relayDeviceId: String?, relayDevicePassword: String?, isRegisteringRelay: Boolean) {
    Text(stringResource(Res.string.settings_anywhere), style = MaterialTheme.typography.titleMedium)
    Text(
        text = stringResource(Res.string.ui_the_connection_server_helps_your_devices_find_ea_16a730),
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
        }
        else -> {
            Text(
                text = stringResource(Res.string.ui_connecting_to_the_server_674f18),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PermissionStepContent(step: HostOnboardingPermissionStep?, remoteControlHint: String?) {
    val l10nDevicePermissions = stringResource(Res.string.platform_device_permissions)
    Text(step?.title?.let { stringResource(it) } ?: l10nDevicePermissions, style = MaterialTheme.typography.titleMedium)
    Text(
        text = listOfNotNull(step?.body?.let { stringResource(it) }, remoteControlHint).distinct().joinToString("\n\n"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
