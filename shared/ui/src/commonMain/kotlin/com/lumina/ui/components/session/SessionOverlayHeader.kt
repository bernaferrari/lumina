package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.components.ConnectionFailedIllustration
import com.lumina.ui.components.LuminaTooltip
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.sessionStatusHint
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_connect_help
import com.lumina.ui.res.session_connection_details
import com.lumina.ui.res.session_connection_interrupted
import com.lumina.ui.res.session_controls_label
import com.lumina.ui.res.session_exit_full_screen_ctrl_alt_enter
import com.lumina.ui.res.session_full_screen_ctrl_alt_enter
import com.lumina.ui.res.session_go_back
import com.lumina.ui.res.session_hide_control_deck
import com.lumina.ui.res.session_hide_controls_cd
import com.lumina.ui.res.session_leave_cd
import com.lumina.ui.res.session_show_control_deck
import com.lumina.ui.res.session_show_controls_cd
import com.lumina.ui.res.session_sign_in_required
import com.lumina.ui.res.status_error
import com.lumina.ui.res.ux_try_again
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SessionHeaderBar(
    title: String,
    connectionStatus: ConnectionStatus,
    onBack: () -> Unit,
    onToggleToolbar: () -> Unit,
    toolbarVisible: Boolean,
    companionMode: Boolean = false,
    companionDeckVisible: Boolean = false,
    onToggleCompanionDeck: () -> Unit = {},
    onConnectionDetails: () -> Unit = {},
    awaitingAuthentication: Boolean = false,
    companionAvailable: Boolean = true,
    tools: (@Composable () -> Unit)? = null,
    trailingTools: (@Composable () -> Unit)? = null,
    fullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val l10nSignInRequired = stringResource(Res.string.session_sign_in_required)
    val l10nConnectionDetails = stringResource(Res.string.session_connection_details)
    val l10nHideControlDeck = stringResource(Res.string.session_hide_control_deck)
    val l10nShowControlDeck = stringResource(Res.string.session_show_control_deck)
    val l10nExitFullScreenCtrl = stringResource(Res.string.session_exit_full_screen_ctrl_alt_enter)
    val l10nFullScreenCtrlAlt = stringResource(Res.string.session_full_screen_ctrl_alt_enter)
    val colors = MaterialTheme.colorScheme
    val connected = connectionStatus == ConnectionStatus.CONNECTED
    // A slim edge-to-edge bar, like a window title bar: identity on the left, tools on the right.
    Row(
        modifier = modifier.fillMaxWidth()
            .background(colors.surface)
            .drawBehind { drawLine(colors.outlineVariant, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1f) }
            .windowInsetsPadding(
                WindowInsets.systemBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            )
            .heightIn(min = 52.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SessionHeaderIcon(OmarchyHomeIcons.Back, stringResource(Res.string.session_leave_cd), onBack)
        Column(Modifier.weight(1f).padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!connected || awaitingAuthentication) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier.size(6.dp).background(
                            if (connectionStatus == ConnectionStatus.ERROR) colors.error else colors.tertiary,
                            CircleShape,
                        ),
                    )
                    Text(
                        text = if (awaitingAuthentication) l10nSignInRequired else sessionStatusHint(connectionStatus),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (connected) tools?.invoke()
        SessionHeaderIcon(
            if (connected) OmarchyHomeIcons.Performance else OmarchyHomeIcons.Info,
            l10nConnectionDetails,
            onConnectionDetails,
        )
        if (connected) {
            if (companionAvailable) {
                SessionHeaderIcon(
                    OmarchyHomeIcons.Grid,
                    if (companionDeckVisible) l10nHideControlDeck else l10nShowControlDeck,
                    onToggleCompanionDeck,
                    selected = companionDeckVisible,
                )
            }
            if (onToggleFullscreen != null) {
                // Desktop: the window can take the whole screen; Ctrl+Alt+Enter does the same from the keyboard.
                SessionHeaderIcon(
                    if (fullscreen) OmarchyHomeIcons.FullscreenExit else OmarchyHomeIcons.Fullscreen,
                    if (fullscreen) l10nExitFullScreenCtrl else l10nFullScreenCtrlAlt,
                    onToggleFullscreen,
                )
            } else if (prefersOnScreenKeyboard && trailingTools != null) {
                trailingTools()
            } else {
                val controlsAction = if (toolbarVisible) {
                    stringResource(Res.string.session_hide_controls_cd)
                } else {
                    stringResource(Res.string.session_show_controls_cd)
                }
                TextButton(
                    onClick = onToggleToolbar,
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = controlsAction
                        selected = toolbarVisible
                    },
                ) {
                    Icon(
                        OmarchyHomeIcons.HideControls,
                        contentDescription = null,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                        tint = if (!toolbarVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(Res.string.session_controls_label), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SessionHeaderIcon(icon: ImageVector, label: String, onClick: () -> Unit, selected: Boolean = false) {
    LuminaTooltip(label) {
        IconButton(onClick = onClick) {
            Icon(
                icon,
                contentDescription = label,
                modifier = Modifier.size(LuminaIconSize.Medium),
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SessionErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
    previouslyConnected: Boolean = false,
) {
    Surface(
        modifier = modifier
            .padding(24.dp)
            .widthIn(max = 480.dp)
            .fillMaxWidth(),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConnectionFailedIllustration()
            Text(
                text = stringResource(
                    if (previouslyConnected) Res.string.session_connection_interrupted else Res.string.status_error,
                ),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(Res.string.session_connect_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
            )
            // One primary action; leaving is the quiet one, as in every Lumina modal footer.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OmarchyTextButton(onClick = onLeave, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.session_go_back))
                }
                OmarchyButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(
                        OmarchyHomeIcons.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(Res.string.ux_try_again))
                }
            }
        }
    }
}
