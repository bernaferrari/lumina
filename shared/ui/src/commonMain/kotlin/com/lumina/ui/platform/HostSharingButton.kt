package com.lumina.ui.platform

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyFilledTonalButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.host_stop_sharing
import com.lumina.ui.res.onb_start_sharing
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

/**
 * The one Start sharing / Stop sharing button every platform's sharing panel shows, so the
 * label, icon and emphasis match on desktop, Android and iOS.
 */
@Composable
internal fun HostSharingButton(
    running: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (running) {
        OmarchyFilledTonalButton(onClick = onStop, modifier = modifier.fillMaxWidth()) {
            Icon(OmarchyHomeIcons.Stop, contentDescription = null, modifier = Modifier.size(LuminaIconSize.Small))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(Res.string.host_stop_sharing))
        }
    } else {
        OmarchyButton(onClick = onStart, modifier = modifier.fillMaxWidth()) {
            Icon(OmarchyHomeIcons.ScreenShare, contentDescription = null, modifier = Modifier.size(LuminaIconSize.Small))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(Res.string.onb_start_sharing))
        }
    }
}
