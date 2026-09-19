package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.ui.components.LuminaManualConnectCard
import com.luminaflex.ui.components.LuminaRelayConnectCard
import com.luminaflex.ui.components.LuminaSupportCodeConnectCard
import com.luminaflex.ui.platform.readClipboardText
import com.luminaflex.ui.platform.supportsMdnsDiscovery
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

private enum class AddComputerPage { Choices, Pairing, Setup, Other }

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
    val uriHandler = LocalUriHandler.current
    val setupCommand = stringResource(Res.string.ux_setup_command)
    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (page != AddComputerPage.Choices && preview == null) {
                    IconButton(onClick = { page = AddComputerPage.Choices }, enabled = !busy) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.back))
                    }
                }
                Text(
                    stringResource(if (preview == null) Res.string.ux_add_computer else Res.string.ux_confirm_computer),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, enabled = !busy) { Icon(Icons.Rounded.Close, stringResource(Res.string.cancel)) }
            }
            if (preview != null) {
                Text(preview.name, style = MaterialTheme.typography.titleLarge)
                Text(preview.address, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(Res.string.ux_pairing_trust), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { showIdentity = !showIdentity }) { Text(stringResource(Res.string.ux_identity_details)) }
                if (showIdentity) {
                    Text(stringResource(Res.string.ux_fingerprint_help), style = MaterialTheme.typography.bodyMedium)
                    SelectionContainer { Text(preview.certificateFingerprint.chunked(4).joinToString(" ")) }
                }
                Button(onClick = onConfirm, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(stringResource(if (busy) Res.string.ux_adding else Res.string.ux_add_open))
                }
            } else {
                when (page) {
                    AddComputerPage.Choices -> {
                        Text(stringResource(Res.string.ux_setup_intro), style = MaterialTheme.typography.bodyLarge)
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
                                Res.string.ux_setup_computer,
                            ),
                            stringResource(Res.string.ux_setup_body),
                            {
                                page =
                                    AddComputerPage.Setup
                            },
                        )
                        TextButton(onClick = { page = AddComputerPage.Other }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(Res.string.ux_more_options))
                        }
                    }
                    AddComputerPage.Pairing -> {
                        Text(stringResource(Res.string.ux_pairing_help), style = MaterialTheme.typography.bodyLarge)
                        OutlinedTextField(
                            value = link,
                            onValueChange = {
                                link = it
                                clipboardEmpty = false
                            },
                            label = { Text(stringResource(Res.string.ux_pairing_link)) },
                            placeholder = { Text("lumina://host?data=…") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                            maxLines = 4,
                            enabled = !busy,
                        )
                        OutlinedButton(onClick = {
                            val text = readClipboardText()
                            clipboardEmpty = text.isNullOrBlank()
                            if (!text.isNullOrBlank()) link = text
                        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.ux_paste)) }
                        if (clipboardEmpty) Text(stringResource(Res.string.ux_clipboard_empty), color = MaterialTheme.colorScheme.error)
                        Button(onClick = {
                            onPreview(link.trim())
                        }, enabled = link.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text(stringResource(if (busy) Res.string.ux_adding else Res.string.ux_review_computer))
                        }
                    }
                    AddComputerPage.Setup -> {
                        Text(stringResource(Res.string.ux_setup_beta), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(Res.string.ux_setup_beta_body), style = MaterialTheme.typography.bodyLarge)
                        OutlinedButton(onClick = {
                            uriHandler.openUri("https://github.com/bernaferrari/luminaflex/blob/main/docs/omarchy-host.md")
                        }) {
                            Text(stringResource(Res.string.ux_host_guide))
                        }
                        Text(stringResource(Res.string.ux_setup_omarchy), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(Res.string.ux_setup_omarchy_body))
                        SelectionContainer { Text(setupCommand, style = MaterialTheme.typography.bodyMedium) }
                        TextButton(onClick = {
                            writeClipboardText(setupCommand)
                            copied = true
                        }) {
                            Text(stringResource(if (copied) Res.string.ux_copied else Res.string.ux_copy_command))
                        }
                        Text(stringResource(Res.string.ux_setup_after))
                        Button(onClick = { page = AddComputerPage.Pairing }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text(stringResource(Res.string.ux_have_link))
                        }
                    }
                    AddComputerPage.Other -> {
                        Text(stringResource(Res.string.ux_other_body), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(Res.string.ux_manual_address), style = MaterialTheme.typography.titleMedium)
                        LuminaManualConnectCard(onAddress)
                        HorizontalDivider()
                        if (relayEnabled) {
                            LuminaRelayConnectCard(false, null, null, onCode)
                            LuminaSupportCodeConnectCard(onSupportCode)
                        } else {
                            Text(stringResource(Res.string.ux_connection_code), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(Res.string.ux_code_unavailable), style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(stringResource(Res.string.ux_existing_service), style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = onVnc, modifier = Modifier.fillMaxWidth()) { Text("VNC") }
                        OutlinedButton(onClick = onRdp, modifier = Modifier.fillMaxWidth()) { Text("Windows · RDP") }
                    }
                }
            }
            if (error != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun SetupChoice(icon: ImageVector, title: String, body: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, null)
        }
    }
}
