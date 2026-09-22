package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContactPage
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.automirrored.outlined.ScreenShare
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.ui.components.OmarchyTextButton

/** Desktop branding and global actions, matching the quieter Omarchy reference header. */
@Composable
internal fun OmarchyDesktopHeader(
    onShare: () -> Unit,
    onOpenAddressBook: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(72.dp)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.42f))
                .padding(horizontal = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LuminaPixelWordmark(Modifier.width(101.dp).height(22.dp))
            Spacer(Modifier.weight(1f))
            OmarchyTextButton(
                onClick = onShare,
                modifier = Modifier.height(48.dp),
                colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Icon(Icons.AutoMirrored.Outlined.ScreenShare, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                androidx.compose.material3.Text(
                    "Share this computer",
                    style = MaterialTheme.typography.bodySmall.copy(letterSpacing = 0.sp),
                )
            }
            IconButton(onClick = onOpenAddressBook, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.ContactPage, contentDescription = "Address book", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Settings, contentDescription = "Settings", modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    }
}
