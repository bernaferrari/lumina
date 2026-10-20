package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * A laptop trackpad under the picture: drag to move, tap to click, two fingers to scroll or
 * right-click, three to switch workspace, with inertia. Docked below the picture, which
 * makes room for it. Moving and resizing windows is done by picking them up in the picture,
 * where you can see what moves and where it lands.
 */
@Composable
internal fun CompanionTrackpadPanel(
    videoSize: Size,
    enabled: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onWorkspaceSwipe: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onKeyboard: (() -> Unit)? = null,
) {
    val localizedCompanionPointerTrackpad = stringResource(Res.string.companion_pointer_trackpad)
    val localizedKeyboard = stringResource(Res.string.ui_keyboard_6662c4)
    val localizedHideTrackpad = stringResource(Res.string.ui_hide_trackpad_478c72)

    val colors = MaterialTheme.colorScheme
    var padSize by remember { mutableStateOf(Size.Zero) }
    // 190dp on a phone held upright; on its side the pad shares ~390dp with the bar and the
    // picture, so it takes under a third of the height instead of most of what's left.
    val windowHeight = with(androidx.compose.ui.platform.LocalDensity.current) {
        androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp()
    }
    val padHeight = (windowHeight * 0.3f).coerceIn(110.dp, 190.dp)
    val send by rememberUpdatedState(onInput)
    val swipe by rememberUpdatedState(onWorkspaceSwipe)
    Column(
        modifier.fillMaxWidth().background(colors.surfaceContainerHigh)
            .border(width = 0.5.dp, color = colors.outlineVariant),
    ) {
        Row(Modifier.fillMaxWidth().height(44.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(OmarchyHomeIcons.Trackpad, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            Text(
                stringResource(Res.string.companion_pointer_trackpad),
                Modifier.padding(start = 8.dp).weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
            )
            if (onKeyboard != null) {
                IconButton(onClick = onKeyboard) { Icon(OmarchyHomeIcons.Keyboard, localizedKeyboard, Modifier.size(20.dp)) }
            }
            IconButton(onClick = onDismiss) { Icon(OmarchyHomeIcons.ChevronDown, localizedHideTrackpad, Modifier.size(20.dp)) }
        }
        Box(
            Modifier
                .padding(start = 10.dp, end = 10.dp, bottom = 10.dp)
                .fillMaxWidth()
                .height(padHeight)
                .background(colors.onSurface.copy(alpha = 0.04f), RoundedCornerShape(4.dp))
                .border(1.dp, colors.outlineVariant, RoundedCornerShape(4.dp))
                .onSizeChanged { padSize = Size(it.width.toFloat(), it.height.toFloat()) }
                .semantics { contentDescription = localizedCompanionPointerTrackpad }
                .then(
                    if (!enabled) {
                        Modifier
                    } else {
                        Modifier.sunshineGestures(
                            SunshinePointerMode.Trackpad,
                            padSize,
                            videoSize,
                            SunshineViewportTransform(),
                        ) { gesture ->
                            if (gesture is SunshineGestureEvent.WorkspaceSwipe) {
                                swipe(gesture.direction)
                            } else {
                                gesture.toSunshineInput()?.let { send(listOf(it)) }
                            }
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(Res.string.ui_drag_to_move_tap_to_click_two_fingers_to_scro_1c36f2),
                Modifier.padding(horizontal = 24.dp),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp),
                color = colors.onSurfaceVariant.copy(alpha = 0.6f),
                textAlign = TextAlign.Center,
            )
        }
    }
}
