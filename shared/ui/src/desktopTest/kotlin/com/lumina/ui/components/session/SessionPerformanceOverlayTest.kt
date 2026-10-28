package com.lumina.ui.components.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.res.Res
import com.lumina.ui.res.perf_desktop_idle
import com.lumina.ui.res.session_disconnected_readings_paused
import com.lumina.ui.res.session_frame_age
import com.lumina.ui.res.session_no_recent_measurements
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionPerformanceOverlayTest {
    private var frameTime = System.nanoTime()
    private val samples =
        listOf(SessionPerformanceSample(30_000, fps = 60.0, presented = true, roundTripMs = 12.0, frameAgeMs = 20.0, encodeMs = 3.0))
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun SemanticsNode.named(value: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    private fun ImageComposeScene.tag(value: String) = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == value }
    private fun ImageComposeScene.draw() {
        repeat(16) {
            Snapshot.sendApplyNotifications()
            frameTime += 16_666_667L
            render(frameTime)
        }
    }
    private fun ImageComposeScene.action(label: String) = nodes().single {
        it.config.getOrNull(SemanticsActions.OnClick) != null && descendants(it).any { child -> child.text(label) || child.named(label) }
    }
    private fun ImageComposeScene.click(point: Offset, type: PointerType = PointerType.Mouse) {
        sendPointerEvent(PointerEventType.Press, point, type = type, buttons = PointerButtons(isPrimaryPressed = true))
        sendPointerEvent(PointerEventType.Release, point, type = type, buttons = PointerButtons())
        draw()
    }

    @Test fun changingReadingsAndPressureCopyKeepsTheCardBoundsStable() {
        var readings by mutableStateOf(emptyList<SessionPerformanceSample>())
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme { SessionPerformanceGraphs(readings, true, true, {}, Modifier.fillMaxSize()) }
        }
        try {
            scene.draw()
            val initial = scene.tag("session-performance-graphs").boundsInRoot
            val reading = samples.single()
            for ((label, sample) in listOf(
                "Readings" to reading,
                "Network pressure" to reading.copy(roundTripMs = 120.0),
                "Encode pressure" to reading.copy(encodeMs = 30.0, frameBudgetMs = 16.0),
                "Queue pressure" to reading.copy(queuedFrames = 2, queueCapacity = 2),
                "Empty again" to SessionPerformanceSample(30_500),
            )) {
                readings = listOf(sample)
                scene.draw()
                assertEquals(initial, scene.tag("session-performance-graphs").boundsInRoot, "$label must not move or resize the card")
            }
            scene.action("About these readings").config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(scene.tag("session-performance-graphs").boundsInRoot.height > initial.height, "About expands only when requested")
        } finally {
            scene.close()
        }
    }

    @Test fun compactViewKeepsDiagnosticsInDetailsAndRecognizesAnIdleDesktop() {
        val idle = samples.single().copy(fps = null, desktopIdle = true)
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme { SessionPerformanceGraphs(listOf(idle), true, true, {}, Modifier.fillMaxSize()) }
        }
        fun texts() = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        try {
            scene.draw()
            assertTrue(l10n(Res.string.perf_desktop_idle) in texts())
            assertFalse(texts().any { it.contains("bottleneck") || it.startsWith("Encode ") || it.contains("Queue ") })
            scene.action("About these readings").config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(texts().any { it.startsWith("Encode ") }, "Detailed measurements stay available on request")
            assertFalse(texts().any { it.contains("no clear bottleneck") })
        } finally {
            scene.close()
        }
    }

    @Test fun productionViewToggleIsOptionalAndPinnedVideoKeepsLocalGraphDrags() {
        var visible by mutableStateOf(false)
        var videoMounts = 0
        var remoteClicks = 0
        val scene = ImageComposeScene(1200, 800, Density(1f)) {
            LuminaTheme {
                SessionControlDeck(
                    visible = true, snapshot = fineControlFixture(), loading = false, errorMessage = null,
                    watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {},
                    fullScreen = true, windowsPinned = true, reduceMotion = true, sessionInputAvailable = true,
                    performanceGraphsVisible = visible, onPerformanceGraphsChange = { visible = it },
                    performanceOverlay = if (visible) {
                        (
                            { modifier ->
                                SessionPerformanceGraphs(
                                    samples,
                                    true,
                                    true,
                                    { visible = false },
                                    modifier,
                                    resolution = IntSize(1920, 1080),
                                )
                            }
                            )
                    } else {
                        null
                    },
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = true, connected = true, error = null,
                        width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                        surface = {
                            DisposableEffect(Unit) {
                                videoMounts++
                                onDispose {}
                            }
                            Box(Modifier.fillMaxSize().clickable { remoteClicks++ }.semantics { contentDescription = "Remote picture" })
                        },
                    ),
                )
            }
        }
        try {
            scene.draw()
            assertFalse(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-performance-graphs" })
            scene.tag("session-more").config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.tag("session-view").config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            val toggle = scene.tag("session-performance-toggle")
            assertEquals(false, toggle.config.getOrNull(SemanticsProperties.Selected))
            toggle.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            val initial = scene.tag("session-performance-graphs").boundsInRoot
            System.getenv("LUMINA_PERFORMANCE_SCREENSHOTS")?.let {
                File(it).mkdirs()
                File(it, "performance-initial.png").writeBytes(scene.render(frameTime).encodeToData()!!.bytes)
            }
            assertTrue(initial.left >= 300, "The graph belongs in the remaining picture, to the right of pinned Windows")
            val start = scene.tag("session-performance-drag").boundsInRoot.center
            val end = Offset(320f, 750f)
            scene.sendPointerEvent(
                PointerEventType.Press,
                start,
                type = PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.sendPointerEvent(PointerEventType.Move, end, type = PointerType.Mouse, buttons = PointerButtons(isPrimaryPressed = true))
            scene.sendPointerEvent(PointerEventType.Release, end, type = PointerType.Mouse, buttons = PointerButtons())
            scene.draw()
            val moved = scene.tag("session-performance-graphs").boundsInRoot
            assertTrue(
                moved.left >= 300 && moved.left < initial.left,
                "Initial $initial, handle $start, dragged $moved; remote clicks $remoteClicks",
            )
            assertTrue(moved.top > initial.top && moved.bottom <= 800)
            scene.click(scene.nodes().single { it.text(l10n(Res.string.session_frame_age)) }.boundsInRoot.center)
            assertEquals(0, remoteClicks, "Graph labels and dragging must never click the remote")
            scene.click(Offset(1100f, 450f))
            assertEquals(1, remoteClicks, "The rest of the picture must remain interactive")
            assertEquals(1, videoMounts, "Opening or moving graphs must preserve the video surface")
            scene.action("Close performance graphs").config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertFalse(visible)
        } finally {
            scene.close()
        }
    }

    @Test fun keyboardPositionChoiceAndCloseAreAvailableOnNarrowLayouts() {
        for ((width, height, scale) in listOf(Triple(390, 800, 1f), Triple(320, 240, 1.8f))) {
            var closed = false
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme { SessionPerformanceGraphs(samples, true, true, { closed = true }, Modifier.fillMaxSize()) }
            }
            try {
                scene.draw()
                val panel = scene.tag("session-performance-graphs").boundsInRoot
                assertTrue(panel.left >= 0 && panel.right <= width && panel.bottom <= height)
                val position = scene.action("Position performance graphs")
                // A 40dp icon button in a 48dp slot: its touch target is the full 48dp
                // (TouchTargetSizeTest checks neighbours never share it).
                assertTrue(position.boundsInRoot.height >= 40)
                position.config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw()
                scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyUp))
                scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
                scene.draw()
                assertTrue(scene.tag("session-performance-graphs").boundsInRoot.left <= 10)
                scene.action("Close performance graphs").config[SemanticsActions.OnClick].action!!.invoke()
                assertTrue(closed)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun receivedResolutionUpdatesWithoutMetricsAndStaysVisibleWhileIdle() {
        val metrics = MutableStateFlow(StreamMetrics(desktopIdleHealthy = true))
        var resolution by mutableStateOf<IntSize?>(IntSize(1920, 1080))
        var connected by mutableStateOf(true)
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme {
                SessionPerformanceOverlay(metrics, null, connected, {}, Modifier.fillMaxSize(), resolution)
            }
        }
        fun assertResolution(expected: String) {
            scene.draw()
            assertTrue(descendants(scene.tag("session-performance-resolution")).any { it.text(expected) })
        }
        try {
            assertResolution("1920 × 1080")
            val bounds = scene.tag("session-performance-graphs").boundsInRoot
            resolution = IntSize(1280, 720)
            assertResolution("1280 × 720")
            assertEquals(bounds, scene.tag("session-performance-graphs").boundsInRoot)
            assertEquals(StreamMetrics(desktopIdleHealthy = true), metrics.value, "Resolution must not depend on a new metrics report")
            connected = false
            assertResolution("—")
            connected = true
            resolution = null
            assertResolution("—")
            resolution = IntSize(2560, 1440)
            assertResolution("2560 × 1440")
        } finally {
            scene.close()
        }
    }

    @Test fun sunshineResolutionUsesReceivedDimensionsAndNeverFallsBackToThePreviousNativePicture() {
        val metrics = MutableStateFlow(StreamMetrics())
        var stream by mutableStateOf<SunshineStreamState?>(
            SunshineStreamState(phase = SunshineStreamPhase.STREAMING, width = 2560, height = 1440),
        )
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme {
                SessionPerformanceOverlay(metrics, null, true, {}, Modifier.fillMaxSize(), IntSize(1920, 1080), sunshineStream = stream)
            }
        }
        fun assertResolution(expected: String) {
            scene.draw()
            assertTrue(descendants(scene.tag("session-performance-resolution")).any { it.text(expected) })
        }
        try {
            assertResolution("2560 × 1440")
            stream = SunshineStreamState(phase = SunshineStreamPhase.CONNECTING, width = 2560, height = 1440)
            assertResolution("—")
            stream = SunshineStreamState(phase = SunshineStreamPhase.STREAMING, width = 1280, height = 720)
            assertResolution("1280 × 720")
            stream = null
            assertResolution("1920 × 1080")
        } finally {
            scene.close()
        }
    }

    @Test fun openingOnAConfirmedIdleDesktopDoesNotShowAnOldLowFrameRate() {
        val metrics = MutableStateFlow(StreamMetrics(presentedFps = 6.0))
        var idle by mutableStateOf(true)
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme {
                SessionPerformanceOverlay(metrics, null, true, {}, Modifier.fillMaxSize(), desktopIdle = idle)
            }
        }
        try {
            scene.draw()
            assertTrue(scene.nodes().any { it.text(l10n(Res.string.perf_desktop_idle)) })
            assertFalse(scene.nodes().any { it.text("6 fps") || it.text(l10n(Res.string.session_no_recent_measurements)) })
            idle = false
            metrics.value = StreamMetrics(presentedFps = 60.0)
            val deadline = System.nanoTime() + 1_500_000_000
            do {
                Thread.sleep(20)
                scene.draw()
            } while (scene.nodes().none { it.text("60 fps") } && System.nanoTime() < deadline)
            assertTrue(scene.nodes().any { it.text("60 fps") }, "Motion must replace Idle with the recent measured frame rate")
            assertFalse(scene.nodes().any { it.text(l10n(Res.string.perf_desktop_idle)) })
        } finally {
            scene.close()
        }
    }

    @Test fun collectionContinuesWithoutKeyboardFocusAndStopsWhenHiddenOrDisconnected() {
        val metrics = MutableStateFlow(StreamMetrics(presentedFps = 60.0, latencyMs = 12.0))
        var visible by mutableStateOf(true)
        var focused by mutableStateOf(true)
        var connected by mutableStateOf(true)
        val scene = ImageComposeScene(500, 450, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused get() = focused
                },
            ) {
                LuminaTheme {
                    if (visible) SessionPerformanceOverlay(metrics, null, connected, { visible = false }, Modifier.fillMaxSize())
                }
            }
        }
        fun awaitSubscriptions(count: Int) {
            val deadline = System.nanoTime() + 1_000_000_000
            do {
                scene.draw()
                if (metrics.subscriptionCount.value == count) return
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            assertEquals(count, metrics.subscriptionCount.value)
        }
        try {
            awaitSubscriptions(1)
            assertTrue(
                scene.nodes().any {
                    it.text(l10n(Res.string.session_no_recent_measurements))
                },
                "A cached StateFlow value is not a fresh reading",
            )
            metrics.value = StreamMetrics(presentedFps = 61.0, latencyMs = 12.0)
            val readingDeadline = System.nanoTime() + 1_500_000_000
            while (scene.nodes().none { it.text("61 fps") } && System.nanoTime() < readingDeadline) {
                Thread.sleep(20)
                scene.draw()
            }
            assertTrue(scene.nodes().any { it.text("61 fps") }, "A new report must reach the bounded sampler")
            focused = false
            awaitSubscriptions(1)
            metrics.value = StreamMetrics(presentedFps = 62.0, latencyMs = 12.0)
            val backgroundDeadline = System.nanoTime() + 1_500_000_000
            while (scene.nodes().none { it.text("62 fps") } && System.nanoTime() < backgroundDeadline) {
                Thread.sleep(20)
                scene.draw()
            }
            assertTrue(scene.nodes().any { it.text("62 fps") }, "Readings continue when another app has keyboard focus")
            connected = false
            awaitSubscriptions(0)
            assertTrue(scene.nodes().any { it.text(l10n(Res.string.session_disconnected_readings_paused)) })
            connected = true
            awaitSubscriptions(1)
            assertTrue(
                scene.nodes().any {
                    it.text(l10n(Res.string.session_no_recent_measurements))
                },
                "Reconnect must wait for a fresh report",
            )
            visible = false
            awaitSubscriptions(0)
            visible = true
            awaitSubscriptions(1)
            scene.action("Close performance graphs").config[SemanticsActions.OnClick].action!!.invoke()
            awaitSubscriptions(0)
        } finally {
            scene.close()
        }
    }
}
