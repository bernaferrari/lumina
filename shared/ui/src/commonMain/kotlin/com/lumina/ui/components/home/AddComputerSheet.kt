package com.lumina.ui.components.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.connectivity.pairing.PairingPreview
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FocusForTextEntry
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.LuminaChoiceDivider
import com.lumina.ui.components.LuminaChoiceGroup
import com.lumina.ui.components.LuminaChoiceRow
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaDialogText
import com.lumina.ui.components.LuminaInlineLink
import com.lumina.ui.components.LuminaSupportCodeConnectCard
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.modalAction
import com.lumina.ui.components.supportCodeDigits
import com.lumina.ui.platform.LuminaBackHandler
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.readClipboardText
import com.lumina.ui.platform.rememberCodeScanner
import com.lumina.ui.platform.supportsGliff
import com.lumina.ui.platform.supportsMdnsDiscovery
import com.lumina.ui.platform.writeClipboardText
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.viewmodel.home.HomeConnectValidation
import org.jetbrains.compose.resources.stringResource

private enum class AddComputerPage { Choices, Nearby, Connect, Setup, Other, Support }

/** A 9-digit Lumina ID as people type or read it aloud ("482 913 076", "482-913-076"); null otherwise. */
internal fun luminaIdDigits(value: String): String? {
    val raw = value.trim()
    if (raw.isEmpty() || raw.any { !it.isDigit() && it != ' ' && it != '-' }) return null
    return raw.filter(Char::isDigit).takeIf { it.length == 9 }
}

internal fun isPairingInvitation(value: String): Boolean {
    val raw = value.trim()
    return raw.startsWith("lumina://", true) ||
        ((raw.startsWith("https://", true) || raw.startsWith("http://", true)) && '#' in raw)
}

/**
 * One intent-first entry point on phone and desktop. Nothing connects or enrolls until
 * the person picks a computer or reviews its identity.
 */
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
    onGliff: () -> Unit = {},
    onDiscover: () -> Unit,
    onAddress: (String) -> Unit,
    onCode: (String, String) -> Unit,
    onSupportCode: (String) -> Unit,
    relayEnabled: Boolean,
    startWithNearby: Boolean = false,
    startWithServices: Boolean = false,
    startWithAddress: Boolean = false,
    /** A tailnet candidate's known address: seeds the address page once, never auto-connects. */
    initialAddress: String = "",
    /** The candidate's known name, shown beside the prefill so the person sees which peer it came from. */
    initialName: String = "",
    nearbyHosts: List<RemoteHost> = emptyList(),
    discovering: Boolean = false,
    discoveryError: String? = null,
    onSelectHost: (String) -> Unit = {},
    supportCodeBusy: Boolean = false,
    supportCodeError: String? = null,
    codeScanner: @Composable ((String) -> Unit) -> (() -> Unit)? = { rememberCodeScanner(it) },
    /**
     * Saved computers' Add: the same pages, but finishing saves the computer instead of opening
     * it, so the one-time support code (which only opens a session) steps aside.
     */
    saveOnly: Boolean = false,
) {
    // Resolve before the modal installs its platform URI handler, preserving the
    // enclosing app's routing (and the same handler used by the calling screen).
    val uriHandler = LocalUriHandler.current
    val l10nPassword = stringResource(Res.string.auth_password)
    val startPage = when {
        startWithNearby -> AddComputerPage.Nearby
        startWithServices -> AddComputerPage.Other
        startWithAddress -> AddComputerPage.Connect
        else -> AddComputerPage.Choices
    }
    var page by rememberSaveable { mutableStateOf(startPage) }
    // A page opened straight from home still has the choices behind it, so Back never
    // jumps out of the dialog from a page the person didn't start on.
    val history = rememberSaveable(
        saver = listSaver<SnapshotStateList<AddComputerPage>, String>(
            save = { pages -> pages.map { it.name } },
            restore = { names -> names.mapNotNull { name -> AddComputerPage.entries.find { it.name == name } }.toMutableStateList() },
        ),
    ) {
        mutableStateListOf<AddComputerPage>().apply {
            if (startPage !=
                AddComputerPage.Choices
            ) {
                add(AddComputerPage.Choices)
            }
        }
    }
    fun go(to: AddComputerPage) {
        history.add(page)
        page = to
    }
    var pairingErrorDismissed by remember(error) { mutableStateOf(false) }
    // Seeded once per prefill value: opening the sheet for a candidate fills
    // the field, while recompositions of the same open sheet never reset what
    // the person has typed (and a reopened sheet starts from its own prefill).
    // Invitations contain private endpoint keys; never serialize this field in saved UI state.
    var address by remember(initialAddress) { mutableStateOf(initialAddress) }
    var clipboardEmpty by remember { mutableStateOf(false) }
    var addressValidationAttempted by remember(initialAddress) { mutableStateOf(false) }
    // Codes are typed like AnyDesk: the ID goes in the same field as an address, and the
    // password field appears as soon as the field holds one.
    val typedId = luminaIdDigits(address)
    var idPassword by remember(typedId) { mutableStateOf("") }
    val typedSupportCode = supportCodeDigits(address)
    val supportAvailable = relayEnabled && !saveOnly
    var supportPrefill by remember { mutableStateOf("") }
    fun submitAddress() {
        val value = address.trim()
        if (busy || supportCodeBusy || value.isEmpty()) return
        if (typedSupportCode != null) {
            if (supportAvailable) {
                supportPrefill = typedSupportCode
                go(AddComputerPage.Support)
                onSupportCode(typedSupportCode)
            }
            return
        }
        if (typedId != null) {
            if (relayEnabled && idPassword.isNotBlank()) onCode(typedId, idPassword.trim())
            return
        }
        if (isPairingInvitation(value)) {
            pairingErrorDismissed = false
            onPreview(value)
        } else {
            pairingErrorDismissed = true
            addressValidationAttempted = true
            val validated = HomeConnectValidation.validateManualAddress(value) ?: return
            onAddress(validated)
        }
    }
    val addressInvalid = addressValidationAttempted &&
        !busy &&
        !isPairingInvitation(address) &&
        typedId == null &&
        typedSupportCode == null &&
        HomeConnectValidation.validateManualAddress(address) == null
    val visibleError = error.takeUnless {
        pairingErrorDismissed || busy || (page != AddComputerPage.Connect && preview == null)
    }
    fun openNearby() {
        go(AddComputerPage.Nearby)
        onDiscover()
    }
    // A pairing code goes straight to reviewing that computer; anything else read from a
    // code (an address, an ID) lands in the field to check before connecting.
    val scan = codeScanner { scanned ->
        address = scanned
        if (page != AddComputerPage.Connect) go(AddComputerPage.Connect)
        if (isPairingInvitation(scanned)) {
            pairingErrorDismissed = false
            onPreview(scanned)
        } else {
            pairingErrorDismissed = true
        }
    }
    LuminaConnectionDialog(
        title = when {
            preview != null -> stringResource(Res.string.add_confirm_title)
            page == AddComputerPage.Nearby -> stringResource(Res.string.ux_nearby)
            page == AddComputerPage.Connect -> stringResource(Res.string.add_address_or_invite)
            page == AddComputerPage.Other -> stringResource(Res.string.add_other_title)
            page == AddComputerPage.Support -> stringResource(Res.string.ux_support_code_title)
            page == AddComputerPage.Setup -> stringResource(Res.string.add_setup_title)
            else -> stringResource(Res.string.ux_add_computer)
        },
        onDismiss = onDismiss,
        busy = busy || supportCodeBusy,
        maxPanelWidth = 460.dp,
        scrollKey = page to (preview != null),
        footer = when {
            // "Add this computer?" is a question, so it gets both answers.
            preview != null -> (
                {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmarchyTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(Res.string.cancel)) }
                        OmarchyButton(onClick = onConfirm, enabled = !busy, modifier = Modifier.modalAction()) {
                            Text(
                                stringResource(
                                    when {
                                        busy -> Res.string.ux_adding
                                        saveOnly -> Res.string.common_save
                                        else -> Res.string.ux_add_open
                                    },
                                ),
                            )
                        }
                    }
                }
                )
            // One primary action in the footer; Paste lives in the field it fills.
            page == AddComputerPage.Connect -> (
                {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmarchyButton(
                            onClick = ::submitAddress,
                            enabled = address.isNotBlank() &&
                                !busy &&
                                !supportCodeBusy &&
                                (typedSupportCode == null || supportAvailable) &&
                                (typedId == null || (relayEnabled && idPassword.isNotBlank())),
                            modifier = Modifier.modalAction(),
                        ) {
                            Text(
                                stringResource(
                                    when {
                                        busy -> Res.string.gliff_checking
                                        isPairingInvitation(address) -> Res.string.ux_review_computer
                                        saveOnly -> Res.string.common_save
                                        else -> Res.string.connect
                                    },
                                ),
                            )
                        }
                    }
                }
                )
            // The guide ends by returning to the ways to add it, instead of repeating them.
            page == AddComputerPage.Setup -> (
                {
                    OmarchyButton(
                        onClick = {
                            history.clear()
                            page = AddComputerPage.Choices
                        },
                        modifier = Modifier.modalAction(),
                    ) { Text(stringResource(Res.string.add_setup_ready)) }
                }
                )
            else -> null
        },
        // Back retraces the pages visited; a page opened directly from home closes the sheet.
        onBack = when {
            preview != null -> null
            history.isNotEmpty() -> ({ page = history.removeAt(history.lastIndex) })
            page != AddComputerPage.Choices -> onDismiss
            else -> null
        },
    ) {
        // System back retraces the visited pages; the dialog's own back dismissal
        // stays as the fallback that closes the sheet.
        LuminaBackHandler(enabled = preview == null && history.isNotEmpty() && !busy && !supportCodeBusy) {
            page = history.removeAt(history.lastIndex)
        }
        if (preview != null) {
            ConfirmComputer(preview)
        } else {
            when (page) {
                AddComputerPage.Choices -> {
                    LuminaChoiceGroup {
                        if (supportAvailable) {
                            LuminaChoiceRow(
                                stringResource(Res.string.ux_support_code_title),
                                {
                                    supportPrefill = ""
                                    go(AddComputerPage.Support)
                                },
                                icon = OmarchyHomeIcons.Key,
                                detail = stringResource(Res.string.ux_support_code_body),
                            )
                            LuminaChoiceDivider()
                        }
                        if (scan != null) {
                            LuminaChoiceRow(
                                stringResource(Res.string.add_scan),
                                scan,
                                icon = OmarchyHomeIcons.Scan,
                                detail = stringResource(Res.string.add_scan_detail),
                            )
                            LuminaChoiceDivider()
                        }
                        if (supportsMdnsDiscovery) {
                            LuminaChoiceRow(
                                stringResource(Res.string.ux_nearby),
                                ::openNearby,
                                icon = OmarchyHomeIcons.Nearby,
                                detail = stringResource(Res.string.ux_nearby_short),
                            )
                            LuminaChoiceDivider()
                        }
                        LuminaChoiceRow(
                            stringResource(Res.string.add_address_or_invite),
                            { go(AddComputerPage.Connect) },
                            icon = OmarchyHomeIcons.Link,
                            detail = stringResource(Res.string.add_address_or_invite_detail),
                        )
                        LuminaChoiceDivider()
                        LuminaChoiceRow(
                            stringResource(Res.string.add_setup),
                            { go(AddComputerPage.Setup) },
                            icon = OmarchyHomeIcons.Computer,
                            detail = stringResource(Res.string.add_setup_detail),
                        )
                    }
                    LuminaInlineLink(
                        stringResource(
                            if (supportsGliff) Res.string.add_other_services else Res.string.add_other_services_without_gliff,
                        ),
                        onClick = { go(AddComputerPage.Other) },
                    )
                }
                AddComputerPage.Nearby -> NearbyComputerResults(
                    nearbyHosts,
                    discovering,
                    discoveryError,
                    onDiscover,
                    onSelectHost,
                    onAddress = { go(AddComputerPage.Connect) },
                )
                AddComputerPage.Connect -> {
                    AddressOrInvitation(
                        value = address,
                        onValueChange = {
                            address = it
                            clipboardEmpty = false
                            pairingErrorDismissed = true
                        },
                        busy = busy,
                        clipboardEmpty = clipboardEmpty,
                        addressInvalid = addressInvalid,
                        onSubmit = ::submitAddress,
                        onPaste = {
                            val text = readClipboardText()
                            clipboardEmpty = text.isNullOrBlank()
                            if (!text.isNullOrBlank()) {
                                address = text.trim()
                                pairingErrorDismissed = true
                            }
                        },
                        prefillNote = when {
                            initialAddress.isBlank() || address != initialAddress -> null
                            initialName.isNotBlank() -> stringResource(Res.string.add_address_prefill_from, initialName)
                            else -> stringResource(Res.string.add_address_prefill)
                        },
                        isId = typedId != null,
                        idAvailable = relayEnabled,
                        supportHint = if (typedSupportCode == null) {
                            null
                        } else {
                            stringResource(
                                when {
                                    saveOnly -> Res.string.add_support_temporary
                                    !relayEnabled -> Res.string.add_support_needs_server
                                    else -> Res.string.ux_support_code_title
                                },
                            )
                        },
                    )
                    if (typedId != null && relayEnabled) {
                        ConnectionFormField(
                            value = idPassword,
                            onValueChange = { idPassword = it.take(32) },
                            label = l10nPassword,
                            placeholder = { Text(stringResource(Res.string.ui_shown_under_the_id_f36f75)) },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Go,
                                autoCorrectEnabled = false,
                            ),
                            onSubmit = ::submitAddress,
                        )
                    }
                }
                AddComputerPage.Setup -> SetupOtherComputer(
                    onOpenGuide = { uriHandler.openUri("https://github.com/bernaferrari/lumina/blob/main/omarchy/README.md") },
                )
                AddComputerPage.Other -> {
                    LuminaDialogText(stringResource(Res.string.ux_existing_service_help))
                    LuminaChoiceGroup {
                        if (supportsGliff) {
                            LuminaChoiceRow(
                                stringResource(Res.string.add_gliff),
                                onGliff,
                                icon = OmarchyHomeIcons.OmarchyMark,
                                detail = stringResource(Res.string.add_gliff_detail),
                            )
                            LuminaChoiceDivider()
                        }
                        LuminaChoiceRow(
                            stringResource(Res.string.ux_windows_remote_desktop),
                            onRdp,
                            icon = OmarchyHomeIcons.WindowsPanes,
                            detail = stringResource(Res.string.ux_windows_remote_desktop_body),
                        )
                        LuminaChoiceDivider()
                        LuminaChoiceRow(
                            stringResource(Res.string.ux_vnc),
                            onVnc,
                            icon = OmarchyHomeIcons.ScreenShare,
                            detail = stringResource(Res.string.ux_vnc_body),
                        )
                    }
                }
                AddComputerPage.Support -> LuminaSupportCodeConnectCard(
                    onSupportCode,
                    embedded = true,
                    busy = supportCodeBusy,
                    error = supportCodeError,
                    initialCode = supportPrefill,
                )
            }
        }
        if (visibleError != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                Icon(
                    OmarchyHomeIcons.Warning,
                    null,
                    Modifier.padding(top = 2.dp).size(LuminaIconSize.Small),
                    tint = MaterialTheme.colorScheme.error,
                )
                Text(
                    visibleError,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** One field for both a plain address and a `lumina://` invitation; the footer button says which it will do. */
@Composable
private fun AddressOrInvitation(
    value: String,
    onValueChange: (String) -> Unit,
    busy: Boolean,
    clipboardEmpty: Boolean,
    addressInvalid: Boolean,
    onSubmit: () -> Unit,
    onPaste: () -> Unit,
    /** Where a prefilled address came from, so the prefill is legible and checkable. */
    prefillNote: String? = null,
    isId: Boolean = false,
    idAvailable: Boolean = true,
    supportHint: String? = null,
) {
    val focus = remember { FocusRequester() }
    val startTyping = remember { value.isBlank() && !busy }
    if (startTyping) {
        FocusForTextEntry(focus)
    } else {
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(Unit) {
            if (!busy && (!prefersOnScreenKeyboard || inputMode.inputMode == InputMode.Keyboard)) focus.requestFocus()
        }
    }
    prefillNote?.let { note ->
        Text(
            note,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val hint = when {
        clipboardEmpty -> Res.string.ux_clipboard_empty
        addressInvalid -> Res.string.protocol_invalid_address
        isId && !idAvailable -> Res.string.add_id_needs_server
        isId -> Res.string.add_id_hint
        else -> null
    }
    ConnectionFormField(
        value = value,
        onValueChange = onValueChange,
        label = stringResource(Res.string.add_address_or_invite),
        showLabel = false,
        placeholder = {
            Text(
                stringResource(Res.string.add_address_placeholder),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        },
        modifier = Modifier.fillMaxWidth(),
        focusRequester = focus,
        singleLine = !isPairingInvitation(value),
        maxLines = 4,
        enabled = !busy,
        isError = addressInvalid,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = if (isId &&
                idAvailable
            ) {
                ImeAction.Next
            } else {
                ImeAction.Go
            },
            autoCorrectEnabled = false,
        ),
        onSubmit = onSubmit,
        // Paste sits in the empty field it would fill, and steps aside once there's text.
        trailingIcon = if (value.isBlank() && !busy) {
            {
                com.lumina.ui.components.OmarchyTextButton(onClick = onPaste, modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(Res.string.add_paste))
                }
            }
        } else {
            null
        },
        supportingText = (supportHint ?: hint?.let { stringResource(it) })?.let { text ->
            { FormFieldHint(text, isError = clipboardEmpty || addressInvalid || (isId && !idAvailable)) }
        },
    )
    if (!isId && supportHint == null && !isPairingInvitation(value)) {
        com.lumina.ui.components.settings.SettingsDisclosure(stringResource(Res.string.add_address_help_title), showHelp) {
            showHelp = !showHelp
        }
        if (showHelp) {
            LuminaDialogText(stringResource(Res.string.add_address_help))
            LuminaDialogText(stringResource(Res.string.add_address_hint))
        }
    }
}

@Composable
private fun SetupOtherComputer(onOpenGuide: () -> Unit) {
    var technicalSetup by rememberSaveable { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val setupCommand = stringResource(Res.string.ux_setup_command)
    Column {
        SetupStep(1, stringResource(Res.string.add_setup_step1_title), stringResource(Res.string.add_setup_step1_body)) {
            LuminaInlineLink(stringResource(Res.string.add_setup_guide), onClick = onOpenGuide)
        }
        SetupStep(2, stringResource(Res.string.add_setup_step2_title), stringResource(Res.string.add_setup_step2_body))
        SetupStep(3, stringResource(Res.string.add_setup_step3_title), stringResource(Res.string.add_setup_step3_body), last = true)
    }
    com.lumina.ui.components.settings.SettingsDisclosure(
        stringResource(if (technicalSetup) Res.string.add_setup_terminal_hide else Res.string.add_setup_terminal),
        technicalSetup,
    ) { technicalSetup = !technicalSetup }
    if (technicalSetup) {
        LuminaDialogText(stringResource(Res.string.ux_setup_omarchy_body))
        SelectionContainer { MonoBlock(setupCommand) }
        OmarchyOutlinedButton(onClick = {
            writeClipboardText(setupCommand)
            copied = true
        }) { Text(stringResource(if (copied) Res.string.ux_copied else Res.string.ux_copy_command)) }
    }
}

/**
 * One step of a vertical stepper. The number sits on the title's line, a hairline joins it
 * to the next step, and every step has the same rhythm. Plain text; never styled like a button.
 */
@Composable
private fun SetupStep(number: Int, title: String, body: String, last: Boolean = false, action: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.width(20.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(20.dp)
                    .border(1.dp, colors.primary.copy(alpha = 0.55f), LuminaCorners.Control),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    number.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.primary,
                )
            }
            if (!last) {
                Box(Modifier.padding(vertical = 4.dp).width(1.dp).weight(1f).background(colors.outlineVariant))
            }
        }
        Column(Modifier.weight(1f).padding(bottom = if (last) 0.dp else 18.dp)) {
            // 20sp line height matches the number box, so both share one center line.
            Text(
                title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
                body,
                Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            action?.invoke()
        }
    }
}

@Composable
private fun ConfirmComputer(preview: PairingPreview) {
    val l10nOpensInNconnectionServer = stringResource(Res.string.home_opens_in_nconnection_server)
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp)
                .clip(LuminaCorners.Pane)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.4f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, LuminaCorners.Pane),
            contentAlignment = Alignment.Center,
        ) {
            Icon(OmarchyHomeIcons.Computer, null, Modifier.size(LuminaIconSize.Large), tint = MaterialTheme.colorScheme.primary)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                preview.name,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            )
            Text(
                preview.address,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (preview.authority == com.lumina.domain.model.PairingAuthorityKind.BROWSER_SCREEN) {
        LuminaDialogText(stringResource(Res.string.ui_view_this_browser_s_shared_screen_keyboard_mouse_d941d3))
        LuminaDialogText(l10nOpensInNconnectionServer.fill(preview.applicationOrigin, preview.relayOrigin))
        return
    }
    LuminaDialogText(stringResource(Res.string.ux_fingerprint_help))
    SelectionContainer { MonoBlock(formatFingerprint(preview.certificateFingerprint)) }
}

/** A 64-bit comparison, grouped for reading. Full fingerprints remain the TLS pins. */
internal fun formatFingerprint(hex: String): String =
    hex.filter { it in "0123456789abcdefABCDEF" }.take(16).uppercase().chunked(4).joinToString(" ")

/** Monospace text in a recessed box: commands, fingerprints, and other exact strings. */
@Composable
internal fun MonoBlock(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.fillMaxWidth()
            .clip(LuminaCorners.Pane)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.7f))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), LuminaCorners.Pane)
            .padding(12.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
}
