package com.lumina.ui.components.session

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.nativeVideoRequiresPresentationSurface
import com.lumina.ui.res.Res
import com.lumina.ui.res.access_could_not_connect
import com.lumina.ui.res.session_connecting
import com.lumina.ui.res.session_reconnecting
import com.lumina.ui.res.session_screen_sharing_unavailable
import com.lumina.ui.res.session_starting_screen_sharing
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionConnectionPresentationTest {
    @Test fun surfaceDependentNativeMountsBeforeItsFirstFrameAndBridgeStillWaits() {
        assertFalse(nativeVideoRequiresPresentationSurface, "Desktop native decoding does not need a mounted surface")
        val frames = MutableStateFlow<VideoFrame?>(null)
        var nativeStream by mutableStateOf(true)
        var overHome by mutableStateOf(true)
        var established = 0
        var surfaces = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            val frame by frames.collectAsState()
            LuminaTheme {
                SessionConnectionPresentation(
                    "Tablet", null, ConnectionStatus.CONNECTED, null, overHome, false,
                    awaitFirstPicture = true, pictureAvailable = frame != null, pictureError = null,
                    pictureRequiresPresentationSurface = nativeStream,
                    onCancel = {}, onRetry = {}, onReady = {
                        established++
                        overHome = false
                    },
                )
                if (!overHome && nativeStream) {
                    DisposableEffect(Unit) {
                        surfaces++
                        // Model the hardware decoder: the first picture can only arrive
                        // after the session UI has attached its output surface.
                        frames.value = frame(1)
                        onDispose {}
                    }
                }
            }
        }
        try {
            scene.settle()
            assertEquals(1, established, "Native surface output must navigate before a picture is available")
            assertEquals(1, surfaces)
            assertTrue(frames.value != null, "Mounting the session surface enables the first frame")
            scene.settle()
            assertEquals(1, established, "The subsequently decoded picture must not repeat navigation")

            // VNC/RDP produce pixels without the native GPU surface, even on a
            // platform where the native decoder itself requires presentation.
            frames.value = null
            nativeStream = false
            overHome = true
            scene.settle()
            assertEquals(1, established)
            assertTrue(l10n(Res.string.session_starting_screen_sharing) in scene.texts())
            frames.value = frame(2)
            scene.settle()
            assertEquals(2, established, "A bridge connection still needs its own decoded picture")
            assertEquals(1, surfaces)
        } finally {
            scene.close()
        }
    }

    @Test fun authenticationAloneDoesNotReplaceHomeAndFirstPictureHandsOffOnce() {
        val frames = MutableStateFlow<VideoFrame?>(null)
        var status by mutableStateOf(ConnectionStatus.CONNECTING)
        var overHome by mutableStateOf(true)
        var established = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            val frame by frames.collectAsState()
            LuminaTheme {
                SessionConnectionPresentation(
                    "Studio", null, status, null, overHome, false,
                    awaitFirstPicture = true, pictureAvailable = frame != null && frames.value != null, pictureError = null,
                    onCancel = {}, onRetry = {}, onReady = {
                        established++
                        overHome = false
                    },
                )
            }
        }
        try {
            scene.settle()
            status = ConnectionStatus.CONNECTED
            scene.settle()
            assertEquals(0, established, "An authenticated connection with no decoded picture must retain progress")
            assertTrue(l10n(Res.string.session_starting_screen_sharing) in scene.texts())
            frames.value = frame(1)
            scene.settle()
            assertEquals(1, established)
            assertFalse(l10n(Res.string.session_starting_screen_sharing) in scene.texts())
            frames.value = frame(2)
            scene.settle()
            assertEquals(1, established, "Every subsequent frame must not repeat navigation")
        } finally {
            scene.close()
        }
    }

    @Test fun missingFirstPictureHasAnHonestRetryAndReplacementWaitsForItsOwnFrame() {
        val frames = MutableStateFlow<VideoFrame?>(null)
        var status by mutableStateOf(ConnectionStatus.CONNECTED)
        var pictureError by mutableStateOf<String?>(null)
        var established = 0
        var retries = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            val frame by frames.collectAsState()
            LuminaTheme {
                SessionConnectionPresentation(
                    "Studio", null, status, null, true, false,
                    awaitFirstPicture = true, pictureAvailable = frame != null && frames.value != null, pictureError = pictureError,
                    onCancel = {},
                    onRetry = {
                        retries++
                        frames.value = null
                        pictureError = null
                        status = ConnectionStatus.RECONNECTING
                    },
                    onReady = { established++ },
                )
            }
        }
        try {
            scene.settle()
            pictureError = "Couldn’t receive the computer’s screen. Try again."
            scene.settle()
            assertTrue(l10n(Res.string.session_screen_sharing_unavailable) in scene.texts())
            assertFalse(l10n(Res.string.access_could_not_connect) in scene.texts(), "Screen failure must not claim authentication failed")
            scene.invoke("Try again")
            assertEquals(1, retries)
            scene.settle()
            status = ConnectionStatus.CONNECTED
            scene.settle()
            assertEquals(0, established)
            frames.value = frame(1)
            scene.settle()
            assertEquals(1, established)
            frames.value = null
            status = ConnectionStatus.RECONNECTING
            scene.settle()
            status = ConnectionStatus.CONNECTED
            scene.settle()
            assertEquals(1, established, "A cleared previous picture cannot admit a replacement connection")
            frames.value = frame(2)
            scene.settle()
            assertEquals(2, established)
        } finally {
            scene.close()
        }
    }

    @Test fun companionOrExplicitlyPausedVideoNeedsNoPictureAndCancelHidesProgressImmediately() {
        var awaitFirstPicture by mutableStateOf(false)
        var status by mutableStateOf(ConnectionStatus.CONNECTED)
        var established = 0
        var cancellations = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                SessionConnectionPresentation(
                    "Studio", null, status, null, true, false,
                    awaitFirstPicture = awaitFirstPicture, pictureAvailable = false, pictureError = null,
                    onCancel = { cancellations++ }, onRetry = {}, onReady = { established++ },
                )
            }
        }
        try {
            scene.settle()
            assertEquals(1, established, "Control-only and explicit video-off sessions are already usable")
            status = ConnectionStatus.RECONNECTING
            awaitFirstPicture = true
            scene.settle()
            scene.invoke("Cancel")
            scene.settle()
            assertEquals(1, cancellations)
            assertFalse(l10n(Res.string.session_reconnecting) in scene.texts(), "Cancel must not wait for engine teardown to hide progress")
        } finally {
            scene.close()
        }
    }

    @Test fun initialConnectionRetryShowsReconnectingAndItsAttemptDetail() {
        val retryDetail = "Trying again (try 2 of 5) in 4s…"
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                SessionConnectDialog(
                    title = "Omarchy",
                    pathLabel = "Reaching Omarchy…",
                    status = ConnectionStatus.RECONNECTING,
                    errorMessage = retryDetail,
                    onCancel = {},
                    onRetry = {},
                )
            }
        }
        try {
            scene.settle()
            assertTrue(l10n(Res.string.session_reconnecting) in scene.texts())
            assertFalse(l10n(Res.string.session_connecting) in scene.texts())
            assertTrue(retryDetail in scene.texts(), "Retry progress must not be hidden by the route label")
        } finally {
            scene.close()
        }
    }

    private fun frame(generation: Long) = VideoFrame(2, 2, generation, ByteArray(16), stride = 8, nativeSessionGeneration = generation)
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
    private fun ImageComposeScene.settle() {
        repeat(4) {
            Snapshot.sendApplyNotifications()
            render().close()
        }
    }
    private fun ImageComposeScene.invoke(label: String) {
        nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }.config[SemanticsActions.OnClick].action!!.invoke()
    }
}
