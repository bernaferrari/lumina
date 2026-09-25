package com.lumina.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.lumina.ui.theme.LuminaTheme
import org.jetbrains.skia.Image
import java.io.File

/** Interactive shared-UI fixture. Host acknowledgements are simulated; no remote input is sent. */
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Lumina — Fine Control review",
        state = rememberWindowState(width = 1200.dp, height = 760.dp),
    ) {
        var snapshot by remember { mutableStateOf(fineControlFixture()) }
        var keyboard by remember { mutableStateOf(false) }
        var draft by remember { mutableStateOf("") }
        var status by remember { mutableStateOf("Resize this window to check adaptive layouts.") }
        LuminaTheme(
            darkTheme = true,
            dynamicColor = false,
            colorSchemeOverride = darkColorScheme(
                primary = Color(0xFFBBC986),
                background = Color(0xFF181C17),
                surface = Color(0xFF181C17),
                onSurface = Color(0xFFE6E8DB),
            ),
        ) {
            Surface {
                Column(Modifier.fillMaxSize()) {
                    if (keyboard) {
                        CompanionStreamKeyboard(
                            true,
                            draft,
                            { draft = it },
                            onDismiss = {},
                            onInput = {},
                            onChord = { status = "Recorded ${it.size} input events locally" },
                            targetKey = "fixture",
                        )
                    } else {
                        SessionControlDeck(
                            true, snapshot, false, null, false, onRefresh = {
                            }, onDismiss = {}, onDisconnect = {}, onInvokeAction = { action ->
                                status = "Requested ${action.type}: ${action.target} (simulated acknowledgement)"
                                when (action.type) {
                                    "focus_window" -> {
                                        val target = snapshot.windows.firstOrNull { it.address == action.target }
                                        snapshot = snapshot.copy(
                                            revision = snapshot.revision + 1,
                                            windows = snapshot.windows.map { it.copy(focused = it.address == action.target) },
                                            workspaces = snapshot.workspaces.map { it.copy(active = it.id == target?.workspaceId) },
                                        )
                                    }
                                    "workspace" -> snapshot = snapshot.copy(
                                        revision = snapshot.revision + 1,
                                        workspaces = snapshot.workspaces.map { it.copy(active = it.id.toString() == action.target) },
                                    )
                                }
                            }, fullScreen = true, hostName = "Studio", sunshineVideoEnabled = true,
                            modifier = Modifier.weight(1f),
                            videoSurface = { FineControlReviewFrame() },
                        )
                    }
                    Row(Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("UI fixture · no live host", Modifier.weight(1f), style = fineControlTypography().labelSmall)
                        TextButton(onClick = {
                            keyboard = !keyboard
                        }) { Text(if (keyboard) "Session" else "Test keyboard", style = fineControlTypography().labelSmall) }
                    }
                }
            }
        }
    }
}

/** An explicitly labelled reference frame; never a production fallback for disconnected video. */
@Composable
internal fun FineControlReviewFrame() {
    val bitmap = remember {
        System.getenv("LUMINA_REVIEW_FRAME")?.let { path ->
            File(path).takeIf { it.isFile }?.readBytes()?.let { Image.makeFromEncoded(it).toComposeImageBitmap() }
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (bitmap !=
            null
        ) {
            Image(bitmap, "Reference desktop image, not a live stream", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Text("Desktop preview · no live host", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(Modifier.align(Alignment.TopStart).padding(8.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .95f)) {
            Text("REFERENCE FRAME · NO LIVE HOST", Modifier.padding(6.dp), style = fineControlTypography().labelSmall)
        }
    }
}
