package com.lumina.ui.components.session

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteCursorDrawingTest {
    @Test fun observerCursorMovesWithoutNewVideoAndResetClearsItsImage() {
        val shape = RemoteCursorShape(2, 2, 1, 1, ByteArray(16) { if (it % 4 == 1 || it % 4 == 3) -1 else 0 })
        val cursors = MutableStateFlow<RemoteCursor?>(RemoteCursor(0, true, .25f, .5f, shape))
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = false
                },
            ) {
                Canvas(Modifier.fillMaxSize().remoteCursorPresentation(cursors, 200, 100, false)) { drawRect(Color.Black) }
            }
        }
        fun settle() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
        }
        fun color(x: Int, y: Int) = scene.render().use { it.toComposeImageBitmap().toPixelMap()[x, y] }
        try {
            settle()
            assertEquals(Color.Green, color(100, 200))
            cursors.value = cursors.value!!.copy(x = .75f)
            settle()
            assertEquals(Color.Black, color(100, 200))
            assertEquals(Color.Green, color(300, 200))
            cursors.value = null
            settle()
            assertEquals(Color.Black, color(300, 200))
        } finally {
            scene.close()
        }
    }

    @Test fun cursorShapeReplacementPreservesUnpremultipliedAlpha() {
        fun shape(red: Boolean) = RemoteCursorShape(
            2,
            2,
            0,
            0,
            ByteArray(16) { index ->
                when (index % 4) {
                    0 -> if (red) 255.toByte() else 0
                    2 -> if (red) 0 else 255.toByte()
                    3 -> 128.toByte()
                    else -> 0
                }
            },
        )
        val cursors = MutableStateFlow<RemoteCursor?>(RemoteCursor(0, true, .25f, .5f, shape(true)))
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = false
                },
            ) {
                Canvas(Modifier.fillMaxSize().remoteCursorPresentation(cursors, 200, 100, false)) { drawRect(Color.Black) }
            }
        }
        fun settle() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
        }
        fun color() = scene.render().use { it.toComposeImageBitmap().toPixelMap()[101, 201] }
        try {
            settle()
            val red = color()
            assertTrue(abs(red.red - 128f / 255) <= 1f / 255)
            assertEquals(0f, red.blue)
            cursors.value = cursors.value!!.copy(shape = shape(false))
            settle()
            val blue = color()
            assertEquals(0f, blue.red)
            assertTrue(abs(blue.blue - 128f / 255) <= 1f / 255)
        } finally {
            scene.close()
        }
    }

    @Test fun trackpadKeepsItsFallbackForMissingAndTransparentHostImages() {
        val cache = CursorImageVisibility()
        assertFalse(cache.hasVisibleImage(null))
        assertFalse(cache.hasVisibleImage(RemoteCursorShape(1, 1, 0, 0, byteArrayOf(0, 0, 0, 0))))
        val visible = RemoteCursorShape(1, 1, 0, 0, byteArrayOf(0, 0, 0, 1))
        assertTrue(cache.hasVisibleImage(visible))
        assertTrue(cache.hasVisibleImage(visible))
        assertFalse(cache.hasVisibleImage(null))
    }

    @Test fun transparentCompositorImageNeverHidesLocalControl() {
        assertFalse(cursorHasVisiblePixels(RemoteCursorShape(1, 1, 0, 0, byteArrayOf(0, 0, 0, 0))))
        assertTrue(cursorHasVisiblePixels(RemoteCursorShape(1, 1, 0, 0, byteArrayOf(0, 0, 0, 1))))
    }
}
