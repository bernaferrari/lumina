package com.lumina.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The backdrop reacts to the pointer but never takes clicks from the content above it. */
@OptIn(ExperimentalComposeUiApi::class)
class OmarchyPixelFieldTest {
    @Test fun pressRipplesTheFieldAndStillReachesContent() {
        var clicks = 0
        val scene = ImageComposeScene(600, 400, Density(1f)) {
            LuminaTheme {
                LuminaOmarchyBackdrop {
                    Box(Modifier.size(600.dp, 400.dp), contentAlignment = Alignment.Center) {
                        OmarchyButton(onClick = { clicks++ }) { Text("Connect") }
                    }
                }
            }
        }
        try {
            fun frame(nanos: Long): ByteArray {
                Snapshot.sendApplyNotifications()
                return scene.render(nanos).encodeToData()!!.bytes
            }
            frame(0)
            val before = frame(50_000_000)
            val center = Offset(300f, 200f)
            scene.sendPointerEvent(PointerEventType.Press, center)
            scene.sendPointerEvent(PointerEventType.Release, center)
            frame(100_000_000)
            val after = frame(400_000_000)
            assertEquals(1, clicks, "The field observes the press without consuming the button’s click")
            assertFalse(before.contentEquals(after), "A press sends a visible ripple through the field")
        } finally {
            scene.close()
        }
    }

    @Test fun restIsStationaryWithoutAnIdleLoop() {
        val scene = ImageComposeScene(600, 400, Density(1f)) {
            LuminaTheme {
                LuminaOmarchyBackdrop { Box(Modifier.size(600.dp, 400.dp)) }
            }
        }
        try {
            fun frame(nanos: Long): ByteArray {
                Snapshot.sendApplyNotifications()
                return scene.render(nanos).encodeToData()!!.bytes
            }
            val first = frame(0)
            val later = frame(5_000_000_000L)
            val muchLater = frame(60_000_000_000L)
            assertTrue(first.contentEquals(later), "No pointer activity: the field holds still")
            assertTrue(first.contentEquals(muchLater), "No idle twinkle loop runs at rest")
        } finally {
            scene.close()
        }
    }
}
