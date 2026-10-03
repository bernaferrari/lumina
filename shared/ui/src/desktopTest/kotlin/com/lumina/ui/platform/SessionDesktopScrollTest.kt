package com.lumina.ui.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.viewmodel.session.SessionLiteralInputMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionDesktopScrollTest {
    @Test fun smoothTrackpadDeltasReachTheWireWithoutBeingRoundedAway() {
        for (reverse in listOf(false, true)) {
            val mapper = SessionLiteralInputMapper()
            val events = mutableListOf<InputEvent>()
            withScene(reverse = reverse, onScroll = { dx, dy ->
                mapper.apply(SunshineInputEvent.Scroll(dx, dy))?.let(events::add)
            }) { scene ->
                repeat(4) { scene.scroll() }
                assertEquals(listOf<InputEvent>(InputEvent.MouseScroll(1, if (reverse) -1 else 1)), events)
            }
        }
    }

    @Test fun localScrollConsumptionAndBackgroundWindowsNeverScrollTheComputer() {
        for ((focused, consume) in listOf(false to false, true to true)) {
            val events = mutableListOf<Pair<Float, Float>>()
            withScene(focused = focused, consume = consume, onScroll = { dx, dy -> events += dx to dy }) { scene ->
                repeat(4) { scene.scroll() }
                assertTrue(events.isEmpty())
            }
        }
    }

    private fun withScene(
        focused: Boolean = true,
        consume: Boolean = false,
        reverse: Boolean = false,
        onScroll: (Float, Float) -> Unit,
        test: (ImageComposeScene) -> Unit,
    ) {
        val scene = ImageComposeScene(200, 200, Density(1f)) {
            Box(Modifier.fillMaxSize().sessionDesktopScrollInput(focused, reverse, onScroll)) {
                if (consume) {
                    Box(
                        Modifier.fillMaxSize().onPointerEvent(PointerEventType.Scroll) { event ->
                            event.changes.forEach { it.consume() }
                        },
                    )
                }
            }
        }
        try {
            scene.render()
            test(scene)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.scroll() {
        sendPointerEvent(PointerEventType.Scroll, Offset(100f, 100f), type = PointerType.Mouse, scrollDelta = Offset(.25f, .25f))
        render()
    }
}
