package com.luminaflex.ui.components.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.components.ConnectionFormField
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.LuminaManualConnectCard
import com.luminaflex.ui.components.LuminaRelayConnectCard
import com.luminaflex.ui.components.LuminaSupportCodeConnectCard
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyOutlinedButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.readClipboardText
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

private enum class AddComputerPage { Choices, Nearby, Address, Pairing, Setup, Other, Code, Support }

/** One intent-first entry point on phone and desktop; no transport is started until chosen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OmarchySetupSheet(
    preview: PairingPreview?,
    error: String?,
    busy: Boolean,
    onPreview: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onVnc: () -> Unit,
    onRdp: () -> Unit,
    onDiscover: () -> Unit,
    onAddress: (String) -> Unit,
    onCode: (String, String) -> Unit,
    onSupportCode: (String) -> Unit,
    relayEnabled: Boolean,
    startWithNearby: Boolean = false,
    startWithServices: Boolean = false,
    nearbyHosts: List<RemoteHost> = emptyList(),
    discovering: Boolean = false,
    discoveryError: String? = null,
    onSelectHost: (String) -> Unit = {},
) {
    var page by rememberSaveable {
        mutableStateOf(
            when {
                startWithNearby -> AddComputerPage.Nearby
                startWithServices -> AddComputerPage.Other
                else -> AddComputerPage.Choices
            },
        )
    }
    var link by remember { mutableStateOf("") }
    var clipboardEmpty by remember { mutableStateOf(false) }
    var showIdentity by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var technicalSetup by rememberSaveable { mutableStateOf(false) }
    var pairingErrorDismissed by remember(error) { mutableStateOf(false) }
    val visibleError = error.takeUnless {
        pairingErrorDismissed || busy || (page != AddComputerPage.Pairing && preview == null)
    }
    val uriHandler = LocalUriHandler.current
    val pairingLinkFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(page, preview) {
        if (page == AddComputerPage.Pairing && preview == null &&
            (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard)
        ) pairingLinkFocus.requestFocus()
    }
    val setupCommand = stringResource(Res.string.ux_setup_command)
    LuminaConnectionDialog(
        title = when {
            preview != null -> stringResource(Res.string.ux_confirm_computer)
            page == AddComputerPage.Nearby -> stringResource(Res.string.ux_nearby)
            page == AddComputerPage.Address -> stringResource(Res.string.ux_connect_by_address)
            page == AddComputerPage.Pairing -> stringResource(Res.string.ux_pairing_link)
            page == AddComputerPage.Other -> stringResource(Res.string.ux_more_ways_to_connect)
            page == AddComputerPage.Code -> stringResource(Res.string.ux_connection_code_title)
            page == AddComputerPage.Support -> stringResource(Res.string.ux_support_code_title)
            page == AddComputerPage.Setup -> stringResource(Res.string.ux_setup_computer_title)
            else -> stringResource(Res.string.ux_add_computer)
        },
        onDismiss = onDismiss,
        busy = busy,
        maxPanelWidth = 450.dp,
        scrollKey = page to (preview != null),
        onBack = if (page == AddComputerPage.Nearby && startWithNearby && preview == null) {
            onDismiss
        } else if (page != AddComputerPage.Choices && preview == null) {
            {
                page = when (page) {
                    AddComputerPage.Code, AddComputerPage.Support -> AddComputerPage.Other
                    else -> AddComputerPage.Choices
                }
            }
        } else if (preview == null) {
            null
        } else {
            null
        },
    ) {
        if (preview != null) {
            Text(preview.name, style = MaterialTheme.typography.titleLarge)
            Text(preview.address, style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(Res.string.ux_pairing_trust), style = MaterialTheme.typography.bodyLarge)
            OmarchyTextButton(onClick = { showIdentity = !showIdentity }) { Text(stringResource(Res.string.ux_identity_details)) }
            if (showIdentity) {
                Text(stringResource(Res.string.ux_fingerprint_help), style = MaterialTheme.typography.bodyMedium)
                SelectionContainer { Text(preview.certificateFingerprint.chunked(4).joinToString(" ")) }
            }
            OmarchyButton(
                onClick = onConfirm,
                shape = RoundedCornerShape(4.dp),
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Text(stringResource(if (busy) Res.string.ux_adding else Res.string.ux_add_open))
            }
        } else {
            when (page) {
                AddComputerPage.Choices -> {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column {
                            if (supportsMdnsDiscovery) {
                                SetupChoice(
                                    OmarchyHomeIcons.Nearby,
                                    stringResource(Res.string.ux_nearby),
                                    stringResource(Res.string.ux_nearby_short),
                                    {
                                        page = AddComputerPage.Nearby
                                        onDiscover()
                                    },
                                    grouped = true,
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                            }
                            SetupChoice(
                                Icons.Rounded.Link,
                                stringResource(Res.string.ux_pairing_link),
                                stringResource(Res.string.ux_pairing_short),
                                { page = AddComputerPage.Pairing },
                                grouped = true,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                            SetupChoice(
                                OmarchyHomeIcons.Computer,
                                stringResource(Res.string.ux_computer_address),
                                stringResource(Res.string.ux_computer_address_short),
                                { page = AddComputerPage.Address },
                                grouped = true,
                            )
                        }
                    }
                    OmarchyTextButton(onClick = { page = AddComputerPage.Setup }, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(stringResource(Res.string.ux_setup_other_computer))
                    }
                    OmarchyTextButton(onClick = { page = AddComputerPage.Other }, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(stringResource(Res.string.ux_more_options))
                    }
                }
                AddComputerPage.Nearby -> {
                    NearbyComputerResults(
                        nearbyHosts,
                        discovering,
                        discoveryError,
                        onDiscover,
                        onSelectHost,
                        onAddress = { page = AddComputerPage.Address },
                    )
                }
                AddComputerPage.Pairing -> {
                    Text(stringResource(Res.string.ux_pairing_help), style = MaterialTheme.typography.bodyLarge)
                    ConnectionFormField(
                        value = link,
                        onValueChange = {
                            link = it
                            clipboardEmpty = false
                            pairingErrorDismissed = true
                        },
                        label = stringResource(Res.string.ux_pairing_link),
                        placeholder = { Text(stringResource(Res.string.ux_pairing_link_placeholder)) },
                        modifier = Modifier.fillMaxWidth(),
                        focusRequester = pairingLinkFocus,
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                        enabled = !busy,
                    )
                    OmarchyOutlinedButton(onClick = {
                        val text = readClipboardText()
                        clipboardEmpty = text.isNullOrBlank()
                        if (!text.isNullOrBlank()) {
                            link = text
                            pairingErrorDismissed = true
                        }
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.ux_paste))
                    }
                    if (clipboardEmpty) {
                        Text(
                            stringResource(Res.string.ux_clipboard_empty),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    OmarchyButton(
                        onClick = {
                            pairingErrorDismissed = false
                            onPreview(link.trim())
                        },
                        shape = RoundedCornerShape(
                            8.dp,
                        ),
                        enabled = link.isNotBlank() && !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    ) {
                        Text(stringResource(if (busy) Res.string.ux_adding else Res.string.ux_review_computer))
                    }
                }
                AddComputerPage.Setup -> {
                    Text(stringResource(Res.string.ux_setup_start), style = MaterialTheme.typography.bodyMedium)
                    SetupStep(
                        "1",
                        stringResource(Res.string.ux_setup_ready_title),
                        stringResource(Res.string.ux_setup_ready_body),
                    )
                    SetupStep(
                        "2",
                        stringResource(Res.string.ux_setup_link_title),
                        stringResource(Res.string.ux_setup_link_body),
                    )
                    SetupStep(
                        "3",
                        stringResource(Res.string.ux_setup_network_title),
                        stringResource(Res.string.ux_setup_network_body),
                    )
                    OmarchyButton(
                        onClick = { page = AddComputerPage.Pairing },
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(stringResource(Res.string.ux_have_link)) }
                    OmarchyTextButton(
                        onClick = { technicalSetup = !technicalSetup },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(
                            stringResource(
                                if (technicalSetup) {
                                    Res.string.ux_hide_technical_setup
                                } else {
                                    Res.string.ux_show_technical_setup
                                },
                            ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Icon(if (technicalSetup) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    if (technicalSetup) {
                        HorizontalDivider()
                        Text(stringResource(Res.string.ux_setup_beta), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(Res.string.ux_setup_beta_body), style = MaterialTheme.typography.bodyMedium)
                        OmarchyOutlinedButton(onClick = {
                            uriHandler.openUri("https://github.com/bernaferrari/luminaflex/blob/main/docs/omarchy-host.md")
                        }) { Text(stringResource(Res.string.ux_host_guide)) }
                        Text(stringResource(Res.string.ux_setup_omarchy), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(Res.string.ux_setup_omarchy_body), style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer { Text(setupCommand, style = MaterialTheme.typography.bodyMedium) }
                        OmarchyTextButton(onClick = {
                            writeClipboardText(setupCommand)
                            copied = true
                        }) { Text(stringResource(if (copied) Res.string.ux_copied else Res.string.ux_copy_command)) }
                    }
                }
                AddComputerPage.Address -> {
                    LuminaManualConnectCard(onAddress, enabled = !busy)
                }
                AddComputerPage.Other -> {
                    Text(
                        stringResource(Res.string.ux_existing_service_help),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SetupChoice(
                        Icons.Rounded.DesktopWindows,
                        stringResource(Res.string.ux_windows_remote_desktop),
                        stringResource(Res.string.ux_windows_remote_desktop_body),
                        onRdp,
                    )
                    SetupChoice(
                        Icons.AutoMirrored.Rounded.ScreenShare,
                        stringResource(Res.string.ux_vnc),
                        stringResource(Res.string.ux_vnc_body),
                        onVnc,
                    )
                    SetupChoice(
                        Icons.Rounded.Pin,
                        stringResource(
                            Res.string.ux_connection_code_title,
                        ),
                        stringResource(Res.string.ux_connection_code_body),
                        {
                            page =
                                AddComputerPage.Code
                        },
                    )
                    if (relayEnabled) {
                        SetupChoice(
                            Icons.Rounded.SupportAgent,
                            stringResource(
                                Res.string.ux_support_code_title,
                            ),
                            stringResource(Res.string.ux_support_code_body),
                            {
                                page =
                                    AddComputerPage.Support
                            },
                        )
                    }
                }
                AddComputerPage.Code -> {
                    if (relayEnabled) {
                        LuminaRelayConnectCard(false, null, null, onCode, embedded = true)
                    } else {
                        Icon(
                            Icons.Rounded.Link,
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(32.dp),
                        )
                        Text(
                            stringResource(Res.string.ux_setup_connection_codes),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            stringResource(Res.string.ux_setup_connection_codes_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OmarchyButton(onClick = {
                            page = AddComputerPage.Address
                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(Res.string.ux_manual_address))
                        }
                    }
                }
                AddComputerPage.Support -> LuminaSupportCodeConnectCard(onSupportCode, embedded = true)
            }
        }
        if (visibleError != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                Text(visibleError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun SetupChoice(icon: ImageVector, title: String, body: String, onClick: () -> Unit, grouped: Boolean = false) {
    Surface(
        onClick = onClick,
        modifier = Modifier.semantics { role = Role.Button },
        shape = RoundedCornerShape(4.dp),
        color = if (grouped) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (grouped) null else BorderStroke(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = if (grouped) 66.dp else 72.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium))
                Text(body, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun SetupStep(number: String, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(4.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                Text(number, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
