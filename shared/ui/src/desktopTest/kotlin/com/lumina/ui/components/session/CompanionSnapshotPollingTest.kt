package com.lumina.ui.components.session

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class CompanionSnapshotPollingTest {
    @Test
    fun theRunningPollUsesTheLatestRefreshCallback() {
        val first = AtomicInteger()
        val second = AtomicInteger()
        // A new session owner (reconnect, replacement engine) hands the deck a new callback
        // without changing any of the loop's keys.
        val refresh = mutableStateOf<() -> Unit>({ first.incrementAndGet() })
        val scene = ImageComposeScene(10, 10, Density(1f)) {
            CompanionSnapshotPolling(
                videoOnly = false,
                fullScreen = false,
                sunshineIdentityAvailable = true,
                nativeVideo = false,
                sunshineVideoEnabled = true,
                onRefresh = refresh.value,
                onProbeSunshine = {},
                intervalMillis = 10,
            )
        }
        var time = 0L
        fun frames(millis: Long) {
            val until = System.currentTimeMillis() + millis
            while (System.currentTimeMillis() < until) {
                Snapshot.sendApplyNotifications()
                time += 16_000_000L
                scene.render(time)
                Thread.sleep(5)
            }
        }
        try {
            frames(100)
            assertTrue(first.get() >= 2, "The deck polls while shown")

            refresh.value = { second.incrementAndGet() }
            frames(30)
            val firstAfterSwap = first.get()
            frames(200)

            assertEquals(firstAfterSwap, first.get(), "The retired owner's refresh must not be called again")
            assertTrue(second.get() >= 2, "The loop must call the current owner's refresh")
        } finally {
            scene.close()
        }
    }
}
