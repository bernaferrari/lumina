package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionPictureInPictureSurfaceTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun tags(scene: ImageComposeScene): Set<String> =
        scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            .toSet()

    private fun clickables(scene: ImageComposeScene): Int =
        scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            .count { it.config.getOrNull(SemanticsActions.OnClick) != null }

    private fun settle(scene: ImageComposeScene) {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            scene.render().close()
        }
    }

    @Test
    fun sunshineSelectsTheSunshineSlotWithoutChromeAndExpansionRestoresChrome() {
        var pinned by mutableStateOf(false)
        val scene = ImageComposeScene(480, 240, Density(1f)) {
            if (pinned) {
                SessionPictureOnlySurface(
                    sunshinePicture = true,
                    videoMounted = true,
                    pictureSize = IntSize(1280, 720),
                    nativeVideo = { modifier -> Box(modifier.testTag("fake-native")) },
                    sunshineVideo = { modifier, _, _ -> Box(modifier.testTag("fake-sunshine")) },
                )
            } else {
                Box(Modifier.fillMaxSize().testTag("normal-session-chrome"))
            }
        }
        try {
            settle(scene)
            assertTrue("normal-session-chrome" in tags(scene))
            assertFalse(SESSION_PICTURE_ONLY_TAG in tags(scene))

            pinned = true
            settle(scene)
            val pinnedTags = tags(scene)
            assertTrue(SESSION_PICTURE_ONLY_TAG in pinnedTags)
            assertTrue(SESSION_PICTURE_SUNSHINE_TAG in pinnedTags)
            assertTrue("fake-sunshine" in pinnedTags)
            assertFalse(SESSION_PICTURE_NATIVE_TAG in pinnedTags)
            assertFalse("fake-native" in pinnedTags)
            assertFalse("normal-session-chrome" in pinnedTags)
            assertEquals(0, clickables(scene), "picture-only video must expose no controls")

            pinned = false
            settle(scene)
            assertTrue("normal-session-chrome" in tags(scene))
            assertFalse(SESSION_PICTURE_ONLY_TAG in tags(scene))
        } finally {
            scene.close()
        }
    }

    @Test
    fun nativeSelectsTheNativeSlotAndEndedVideoLeavesOnlyBlack() {
        var mounted by mutableStateOf(true)
        val scene = ImageComposeScene(240, 480, Density(1f)) {
            SessionPictureOnlySurface(
                sunshinePicture = false,
                videoMounted = mounted,
                pictureSize = IntSize(720, 1280),
                nativeVideo = { modifier -> Box(modifier.testTag("fake-native")) },
                sunshineVideo = { modifier, _, _ -> Box(modifier.testTag("fake-sunshine")) },
            )
        }
        try {
            settle(scene)
            assertTrue(SESSION_PICTURE_NATIVE_TAG in tags(scene))
            assertTrue("fake-native" in tags(scene))
            assertFalse(SESSION_PICTURE_SUNSHINE_TAG in tags(scene))

            mounted = false
            settle(scene)
            assertTrue(SESSION_PICTURE_ONLY_TAG in tags(scene))
            assertFalse(SESSION_PICTURE_NATIVE_TAG in tags(scene))
            assertFalse(SESSION_PICTURE_SUNSHINE_TAG in tags(scene))
        } finally {
            scene.close()
        }
    }
}
