package com.lumina.ui.components.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * The app bar for home on every size: the wordmark, sharing this computer, and settings.
 * Everything about other computers lives in the list below, not up here.
 */
@Composable
internal fun LuminaHomeBar(
    onShare: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onInvitation: (() -> Unit)? = null,
    onReceivedFiles: (() -> Unit)? = null,
) {
    val localizedReceivedFiles = stringResource(Res.string.ui_received_files_0d5314)
    val localizedHomeShareInvitation = stringResource(Res.string.home_share_invitation)

    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.42f)).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(if (compact) 60.dp else 68.dp)
                .padding(start = if (compact) 20.dp else 32.dp, end = if (compact) 8.dp else 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // 5×7 letters on a 35×7 grid: 2.5dp cells on phones, 3dp on larger windows.
            LuminaPixelWordmark(Modifier.width(if (compact) 87.5.dp else 105.dp).height(if (compact) 17.5.dp else 21.dp))
            Spacer(Modifier.weight(1f))
            if (onReceivedFiles != null) {
                IconButton(onClick = onReceivedFiles, modifier = Modifier.size(48.dp)) {
                    Icon(OmarchyHomeIcons.Download, localizedReceivedFiles, Modifier.size(20.dp), tint = muted)
                }
            }
            if (onShare != null) {
                if (compact) {
                    IconButton(onClick = onShare, modifier = Modifier.size(48.dp)) {
                        Icon(
                            OmarchyHomeIcons.ScreenShare,
                            stringResource(com.lumina.ui.platform.shareThisDeviceLabel()),
                            Modifier.size(20.dp),
                            tint = muted,
                        )
                    }
                } else {
                    OmarchyTextButton(
                        onClick = onShare,
                        modifier = Modifier.heightIn(min = 44.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = muted),
                    ) {
                        Icon(OmarchyHomeIcons.ScreenShare, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(com.lumina.ui.platform.shareThisDeviceLabel()),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                        )
                    }
                }
            }
            if (onInvitation != null) {
                IconButton(onClick = onInvitation, modifier = Modifier.size(48.dp)) {
                    Icon(OmarchyHomeIcons.Link, localizedHomeShareInvitation, Modifier.size(20.dp), tint = muted)
                }
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                Icon(OmarchyHomeIcons.Settings, stringResource(Res.string.home_settings_cd), Modifier.size(20.dp), tint = muted)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}
