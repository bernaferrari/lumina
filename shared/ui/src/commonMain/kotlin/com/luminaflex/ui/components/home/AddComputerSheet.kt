package com.luminaflex.ui.components.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.ui.components.LuminaManualConnectCard
import com.luminaflex.ui.components.LuminaRelayConnectCard
import com.luminaflex.ui.components.LuminaSupportCodeConnectCard
import com.luminaflex.ui.platform.readClipboardText
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

private enum class AddComputerPage { Choices, Address, Pairing, Setup, Other, Code, Support }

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
) {
    var page by rememberSaveable { mutableStateOf(AddComputerPage.Choices) }
    var link by remember { mutableStateOf("") }
    var clipboardEmpty by remember { mutableStateOf(false) }
    var showIdentity by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var technicalSetup by rememberSaveable { mutableStateOf(false) }
    var pairingErrorDismissed by remember(error) { mutableStateOf(false) }
    val visibleError = error.takeUnless {
        pairingErrorDismissed || busy || (page != AddComputerPage.Pairing && preview == null)
    }
    val bodyScroll = key(page, preview != null) { rememberScrollState() }
    val uriHandler = LocalUriHandler.current
    val setupCommand = stringResource(Res.string.ux_setup_command)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panelHeight = (maxHeight - 48.dp).coerceAtLeast(120.dp)
        val panelWidth = (maxWidth - 32.dp).coerceIn(0.dp, 520.dp)
        Dialog(
            onDismissRequest = { if (!busy) onDismiss() },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !busy, dismissOnClickOutside = !busy),
        ) {
            Surface(
                modifier = Modifier.imePadding().width(panelWidth).heightIn(max = panelHeight),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                shadowElevation = 16.dp,
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 16.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (page != AddComputerPage.Choices && preview == null) {
                            IconButton(onClick = {
                                page = when (page) {
                                    AddComputerPage.Code, AddComputerPage.Support -> AddComputerPage.Other
                                    else -> AddComputerPage.Choices
                                }
                            }, enabled = !busy) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.back))
                            }
                        }
                        Text(
                            when {
                                preview != null -> stringResource(Res.string.ux_confirm_computer)
                                page == AddComputerPage.Address -> stringResource(Res.string.ux_connect_by_address)
                                page == AddComputerPage.Pairing -> stringResource(Res.string.ux_pairing_link)
                                page == AddComputerPage.Other -> stringResource(Res.string.ux_more_ways_to_connect)
                                page == AddComputerPage.Code -> stringResource(Res.string.ux_connection_code_title)
                                page == AddComputerPage.Support -> stringResource(Res.string.ux_support_code_title)
                                page == AddComputerPage.Setup -> stringResource(Res.string.ux_setup_computer_title)
                                else -> stringResource(Res.string.ux_add_computer)
                            },
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismiss, enabled = !busy) { Icon(Icons.Rounded.Close, stringResource(Res.string.cancel)) }
                    }
                    Column(
                        Modifier.weight(
                            1f,
                            fill = false,
                        ).verticalScroll(bodyScroll).padding(horizontal = 24.dp).padding(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (preview != null) {
                            Text(preview.name, style = MaterialTheme.typography.titleLarge)
                            Text(preview.address, style = MaterialTheme.typography.bodyMedium)
                            Text(stringResource(Res.string.ux_pairing_trust), style = MaterialTheme.typography.bodyLarge)
                            TextButton(onClick = { showIdentity = !showIdentity }) { Text(stringResource(Res.string.ux_identity_details)) }
                            if (showIdentity) {
                                Text(stringResource(Res.string.ux_fingerprint_help), style = MaterialTheme.typography.bodyMedium)
                                SelectionContainer { Text(preview.certificateFingerprint.chunked(4).joinToString(" ")) }
                            }
                            Button(
                                onClick = onConfirm,
                                shape = RoundedCornerShape(8.dp),
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                            ) {
                                Text(stringResource(if (busy) Res.string.ux_adding else Res.string.ux_add_open))
                            }
                        } else {
                            when (page) {
                                AddComputerPage.Choices -> {
                                    Text(
                                        stringResource(Res.string.ux_add_computer_intro),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    if (supportsMdnsDiscovery) {
                                        SetupChoice(
                                            Icons.Rounded.Radar,
                                            stringResource(Res.string.ux_nearby),
                                            stringResource(Res.string.ux_nearby_body),
                                            onDiscover,
                                        )
                                    }
                                    SetupChoice(
                                        Icons.Rounded.Link,
                                        stringResource(
                                            Res.string.ux_pairing_link,
                                        ),
                                        stringResource(Res.string.ux_pairing_body),
                                        {
                                            page =
                                                AddComputerPage.Pairing
                                        },
                                    )
                                    SetupChoice(
                                        Icons.Rounded.Computer,
                                        stringResource(
                                            Res.string.ux_computer_address,
                                        ),
                                        stringResource(Res.string.ux_computer_address_body),
                                        {
                                            page =
                                                AddComputerPage.Address
                                        },
                                    )
                                    TextButton(onClick = { page = AddComputerPage.Other }, modifier = Modifier.heightIn(min = 48.dp)) {
                                        Text(stringResource(Res.string.ux_more_options))
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                                    TextButton(
                                        onClick = { page = AddComputerPage.Setup },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) {
                                        Text(stringResource(Res.string.ux_setup_help_action))
                                    }
                                }
                                AddComputerPage.Pairing -> {
                                    Text(stringResource(Res.string.ux_pairing_help), style = MaterialTheme.typography.bodyLarge)
                                    OutlinedTextField(
                                        value = link,
                                        onValueChange = {
                                            link = it
                                            clipboardEmpty = false
                                            pairingErrorDismissed = true
                                        },
                                        label = { Text(stringResource(Res.string.ux_pairing_link)) },
                                        placeholder = { Text(stringResource(Res.string.ux_pairing_link_placeholder)) },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(8.dp),
                                        minLines = 2,
                                        maxLines = 4,
                                        enabled = !busy,
                                    )
                                    OutlinedButton(onClick = {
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
                                    Button(onClick = {
                                        pairingErrorDismissed = false
                                        onPreview(link.trim())
                                    }, enabled = link.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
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
                                    Button(
                                        onClick = { page = AddComputerPage.Pairing },
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text(stringResource(Res.string.ux_have_link)) }
                                    TextButton(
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
                                        OutlinedButton(onClick = {
                                            uriHandler.openUri("https://github.com/bernaferrari/luminaflex/blob/main/docs/omarchy-host.md")
                                        }) { Text(stringResource(Res.string.ux_host_guide)) }
                                        Text(stringResource(Res.string.ux_setup_omarchy), style = MaterialTheme.typography.titleMedium)
                                        Text(stringResource(Res.string.ux_setup_omarchy_body), style = MaterialTheme.typography.bodyMedium)
                                        SelectionContainer { Text(setupCommand, style = MaterialTheme.typography.bodyMedium) }
                                        TextButton(onClick = {
                                            writeClipboardText(setupCommand)
                                            copied = true
                                        }) { Text(stringResource(if (copied) Res.string.ux_copied else Res.string.ux_copy_command)) }
                                    }
                                }
                                AddComputerPage.Address -> {
                                    Text(
                                        stringResource(Res.string.ux_computer_address_help),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    LuminaManualConnectCard(onAddress, enabled = !busy)
                                    TextButton(
                                        onClick = { page = AddComputerPage.Setup },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text(stringResource(Res.string.ux_address_help_action)) }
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
                                        LuminaRelayConnectCard(false, null, null, onCode)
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
                                        Button(onClick = {
                                            page = AddComputerPage.Address
                                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                            Text(stringResource(Res.string.ux_manual_address))
                                        }
                                    }
                                }
                                AddComputerPage.Support -> LuminaSupportCodeConnectCard(onSupportCode)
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
            }
        }
    }
}

@Composable
private fun SetupChoice(icon: ImageVector, title: String, body: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.semantics { role = Role.Button },
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(10.dp).size(22.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun SetupStep(number: String, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)) {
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
