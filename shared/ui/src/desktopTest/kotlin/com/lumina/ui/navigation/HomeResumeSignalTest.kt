package com.lumina.ui.navigation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Home is recomposed from scratch whenever it becomes visible again (back from Settings)
 * and is also drawn behind a session that is still connecting. Neither may replay an
 * earlier session's return, which reset Home and restarted discovery mid-connect.
 */
@OptIn(ExperimentalComposeUiApi::class)
class HomeResumeSignalTest {
    private class Host(val signal: HomeResumeSignal) {
        val rootHomeShown = mutableStateOf(true)
        val homeBehindSession = mutableStateOf(false)
        var rootResumes = 0
        var behindResumes = 0
        private var time = 0L
        val scene = ImageComposeScene(10, 10, Density(1f)) {
            if (rootHomeShown.value) ConsumeHomeResume(signal) { rootResumes++ }
            // LuminaNavHost passes no signal to the Home behind a connecting session.
            if (homeBehindSession.value) ConsumeHomeResume(null) { behindResumes++ }
        }

        fun frame() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                time += 16_000_000L
                scene.render(time)
            }
        }
    }

    @Test
    fun eachSessionReturnResumesHomeExactlyOnce() {
        val host = Host(HomeResumeSignal())
        try {
            host.frame()
            assertEquals(0, host.rootResumes, "First launch is not a return")

            // Open a session and come back.
            host.rootHomeShown.value = false
            host.frame()
            host.signal.raise()
            host.rootHomeShown.value = true
            host.frame()
            assertEquals(1, host.rootResumes)

            // Settings and back: a fresh Home composition with an old, consumed return.
            host.rootHomeShown.value = false
            host.frame()
            host.rootHomeShown.value = true
            host.frame()
            assertEquals(1, host.rootResumes, "Returning from Settings must not replay the session return")

            // A second session connects over Home: its Home must stay untouched.
            host.rootHomeShown.value = false
            host.homeBehindSession.value = true
            host.frame()
            assertEquals(0, host.behindResumes, "A connecting session must not reset the Home behind it")
            assertEquals(1, host.rootResumes)

            // It ends: exactly one more resume.
            host.homeBehindSession.value = false
            host.signal.raise()
            host.rootHomeShown.value = true
            host.frame()
            assertEquals(2, host.rootResumes)
        } finally {
            host.scene.close()
        }
    }

    @Test
    fun aReturnRaisedWhileHomeIsShowingIsConsumedOnce() {
        val signal = HomeResumeSignal()
        val host = Host(signal)
        try {
            host.frame()
            signal.raise()
            host.frame()
            host.frame()
            assertEquals(1, host.rootResumes)
            assertEquals(false, signal.consume(), "A consumed return is gone for any later Home")
        } finally {
            host.scene.close()
        }
    }
}
