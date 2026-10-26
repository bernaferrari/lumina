package com.lumina.ui.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class RemoteSessionShortcutOwnershipTest {
    @Test fun commandWBelongsToTheFocusedRemoteInsteadOfClosingTheLocalSession() {
        var backRequests = 0
        var remoteKeys = 0
        val scene = ImageComposeScene(320, 200, Density(1f)) {
            Box(
                Modifier.fillMaxSize().luminaPlatformBackShortcuts(
                    enabled = true,
                    escapeNavigatesBack = false,
                    onBack = { backRequests++ },
                ),
            ) {
                Box(
                    Modifier.fillMaxSize().sessionFocusedHardwareInput({}) {
                        if (it.type == KeyEventType.KeyDown) remoteKeys++
                        true
                    },
                )
            }
        }
        try {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
            scene.sendPointerEvent(PointerEventType.Press, Offset(40f, 40f), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, Offset(40f, 40f), type = PointerType.Mouse)
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
            scene.sendKeyEvent(KeyEvent(Key.W, KeyEventType.KeyDown, isMetaPressed = true))
            assertEquals(0, backRequests, "The global back shortcut cannot steal a remote application's key chord")
            assertEquals(1, remoteKeys)
        } finally {
            scene.close()
        }
    }

    @Test fun commandWStillClosesALocalSettingsOrDetailsPage() {
        var backRequests = 0
        val scene = ImageComposeScene(320, 200, Density(1f)) {
            Box(
                Modifier.fillMaxSize().luminaPlatformBackShortcuts(
                    enabled = true,
                    escapeNavigatesBack = true,
                    onBack = { backRequests++ },
                ).sessionFocusedHardwareInput({}) { false },
            )
        }
        try {
            scene.render().close()
            scene.sendPointerEvent(PointerEventType.Press, Offset(40f, 40f), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, Offset(40f, 40f), type = PointerType.Mouse)
            scene.render().close()
            scene.sendKeyEvent(KeyEvent(Key.W, KeyEventType.KeyDown, isMetaPressed = true))
            assertEquals(1, backRequests)
        } finally {
            scene.close()
        }
    }
}
